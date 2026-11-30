package rw.corebanking;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.fasterxml.jackson.databind.JsonNode;
import java.math.BigDecimal;
import java.time.Duration;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import rw.corebanking.calendar.BusinessDateService;
import rw.corebanking.security.Role;
import rw.corebanking.staff.Staff;

/** Collateral and guarantors on loans, restructuring, and the compliance watch list. */
class LoanSecurityTest extends AccountTestSupport {

    @Autowired
    BusinessDateService days;

    Staff co;
    Staff cm;
    Staff compliance2;
    String tag;

    @BeforeEach
    void lenders() {
        co = newStaff(Role.CREDIT_OFFICER);
        cm = newStaff(Role.CREDIT_MANAGER);
        compliance2 = newStaff(Role.COMPLIANCE);
        StringBuilder t = new StringBuilder("Zor");
        for (char ch : suffix.toCharArray()) {
            t.append((char) ('a' + (ch - '0')));
        }
        tag = t.toString();
    }

    @AfterEach
    void tidy() {
        jdbc.update("UPDATE bank_calendar SET working_days = '1,2,3,4,5', max_days_ahead = 4, back_value_days = 30", Map.of());
        jdbc.update("UPDATE watchlist SET active = false WHERE name ILIKE :t OR aliases ILIKE :t", Map.of("t", "%" + tag + "%"));
    }

    String person(String first, String last) throws Exception {
        UUID branch = UUID.randomUUID();
        jdbc.update("INSERT INTO branches (id, code, name) VALUES (:id, :code, 'Security branch')", new MapSqlParameterSource()
                .addValue("id", branch).addValue("code", "S" + ThreadLocalRandom.current().nextInt(100000, 999999)));
        Map<String, Object> c = new HashMap<>();
        c.put("type", "INDIVIDUAL");
        c.put("branch_id", branch.toString());
        c.put("first_name", first);
        c.put("last_name", last);
        c.put("date_of_birth", "1985-03-01");
        c.put("nationality", "RW");
        c.put("id_type", "NATIONAL_ID");
        c.put("id_number", "11985" + String.format("%011d", ThreadLocalRandom.current().nextLong(1, 99_999_999_999L)));
        c.put("source_of_funds", "Business");
        JsonNode opened = ok(postAs(officer, "/api/customers", c));
        approve(compliance, opened);
        return opened.get("id").asText();
    }

    JsonNode loan(String id) throws Exception {
        return ok(mvc.perform(get("/api/loans/" + id).with(as(co))));
    }

    static BigDecimal dec(JsonNode n) {
        return new BigDecimal(n.asText());
    }

    @Test
    void collateralCoversTheLoanAndRestructuringSpreadsWhatIsOwedOverNewTerms() throws Exception {
        jdbc.update("UPDATE bank_calendar SET working_days = '1,2,3,4,5,6,7', max_days_ahead = 4", Map.of());
        LocalDate p = days.current().date();
        LocalDate s = days.systemDate();
        if (p.isAfter(s)) {
            clock.advance(Duration.ofDays(ChronoUnit.DAYS.between(s, p)));
        }
        products();
        String code = "LS-" + suffix;
        approve(finance2, ok(postAs(finance, "/api/loan-products", Map.of("code", code, "name", "Business loan", "method", "ANNUITY",
                "interest_rate", "12", "min_amount", "100000", "max_amount", "50000000", "min_term", 1, "max_term", 60, "fee_percent", "0"))));
        String c = customer();
        String acct = open(c, "CUR-" + suffix, Map.of());
        JsonNode applied = ok(postAs(co, "/api/loans", Map.of("customer_id", c, "product_code", code, "account_id", acct,
                "amount", "1200000", "term_months", 12, "purpose", "Stock", "sector", "TRADE")));
        approve(cm, applied);
        String id = applied.get("id").asText();

        // A guarantor's deposit held as a lien, a plot of land, and a guarantee.
        String g = person("Damien", "Nsengiyumva");
        String gacct = open(g, "CUR-" + suffix, Map.of());
        cashIn(gacct, "500000");
        postAs(co, "/api/loans/" + id + "/collateral", Map.of("kind", "DEPOSIT", "description", "Guarantor's deposit", "value", "600000",
                "account_id", gacct)).andExpect(jsonPath("$.code").value("insufficient_funds"));
        ok(postAs(co, "/api/loans/" + id + "/collateral", Map.of("kind", "DEPOSIT", "description", "Guarantor's deposit", "value", "400000",
                "account_id", gacct)));
        assertThat(dec(ok(mvc.perform(get("/api/accounts/" + gacct).with(as(officer)))).get("available"))).isEqualByComparingTo("100000");
        JsonNode land = ok(postAs(co, "/api/loans/" + id + "/collateral", Map.of("kind", "LAND", "description", "Plot in Kicukiro",
                "value", "2000000", "reference", "UPI 1/03/04/123", "valued_on", p.toString())));
        postAs(co, "/api/loans/" + id + "/collateral", Map.of("kind", "GUARANTEE", "description", "Personal guarantee", "value", "300000",
                "guarantor_customer_id", c)).andExpect(jsonPath("$.code").value("own_guarantee"));
        ok(postAs(co, "/api/loans/" + id + "/collateral", Map.of("kind", "GUARANTEE", "description", "Personal guarantee", "value", "300000",
                "guarantor_customer_id", g)));
        JsonNode l = loan(id);
        assertThat(l.get("collateral")).hasSize(3);
        assertThat(dec(l.get("collateral_value"))).isEqualByComparingTo("2700000");
        assertThat(dec(l.get("cover_percent"))).isEqualByComparingTo("225.0");

        // Releasing before the loan is repaid needs the credit manager.
        JsonNode release = ok(postAs(co, "/api/loans/" + id + "/collateral/" + land.get("id").asText() + "/release",
                Map.of("reason", "Replaced by a vehicle")));
        postAs(co, "/api/approvals/" + release.get("approval_id").asText() + "/approve", Map.of()).andExpect(status().is4xxClientError());
        approve(cm, release);
        assertThat(dec(loan(id).get("collateral_value"))).isEqualByComparingTo("700000");

        // Restructured: what is owed over 24 months at 10%, from today.
        postAs(co, "/api/loans/" + id + "/restructure", Map.of("interest_rate", "10", "term_months", 24, "grace_months", 24,
                "reason", "x")).andExpect(jsonPath("$.code").value("invalid_grace"));
        JsonNode asked = ok(postAs(co, "/api/loans/" + id + "/restructure", Map.of("interest_rate", "10", "term_months", 24, "grace_months", 1,
                "reason", "Sales fell after the road works")));
        postAs(co, "/api/loans/" + id + "/restructure", Map.of("interest_rate", "9", "term_months", 18, "reason", "Again"))
                .andExpect(jsonPath("$.code").value("restructure_pending"));
        approve(cm, asked);
        l = loan(id);
        assertThat(l.get("restructured").asBoolean()).isTrue();
        assertThat(l.get("restructure_count").asInt()).isEqualTo(1);
        assertThat(dec(l.get("interest_rate"))).isEqualByComparingTo("10");
        assertThat(l.get("maturity_date").asText()).isEqualTo(p.plusMonths(24).toString());
        assertThat(l.get("schedule")).hasSize(36);
        BigDecimal unpaid = BigDecimal.ZERO;
        for (JsonNode r : l.get("schedule")) {
            unpaid = unpaid.add(dec(r.get("principal")).subtract(dec(r.get("paid_principal"))));
        }
        assertThat(unpaid).isEqualByComparingTo("1200000");
        assertThat(dec(l.get("schedule").get(12).get("principal"))).isEqualByComparingTo("0");   // interest only in the grace month
        JsonNode returns = ok(mvc.perform(get("/api/returns/loan-classification").with(as(finance))));
        assertThat(returns.get("restructured").get("loans").asInt()).isGreaterThanOrEqualTo(1);

        // Repaid in full: the lien comes off and the remaining security is released.
        cashIn(acct, "100000");
        ok(postAs(co, "/api/loans/" + id + "/repayments", Map.of("amount", loan(id).get("payoff").asText())));
        l = loan(id);
        assertThat(l.get("status").asText()).isEqualTo("CLOSED");
        for (JsonNode k : l.get("collateral")) {
            assertThat(k.get("status").asText()).isEqualTo("RELEASED");
        }
        assertThat(dec(ok(mvc.perform(get("/api/accounts/" + gacct).with(as(officer)))).get("available"))).isEqualByComparingTo("500000");
    }

    @Test
    void customersAreScreenedAgainstTheWatchList() throws Exception {
        postAs(officer, "/api/watchlist", Map.of("name", "Eric " + tag + " Habimana", "kind", "SANCTIONS", "source", "UN"))
                .andExpect(status().isForbidden());
        ok(postAs(compliance, "/api/watchlist", Map.of("name", "Eric " + tag + " Habimana", "aliases", "E. " + tag + "; Rico " + tag,
                "kind", "SANCTIONS", "source", "UN Security Council", "reference", "QDi.999")));

        // Opening a matching customer: the request says so and compliance gets an alert.
        String c = person("Éric", tag);
        UUID cid = UUID.fromString(c);
        Integer alerts = jdbc.queryForObject("SELECT count(*) FROM aml_alerts WHERE customer_id = :c AND rule = 'WATCHLIST'", Map.of("c", cid), Integer.class);
        assertThat(alerts).isEqualTo(1);
        String summary = jdbc.queryForObject("""
                SELECT summary FROM approvals WHERE kind = 'CUSTOMER_ONBOARDING' AND payload ->> 'customer_id' = :c
                """, Map.of("c", c), String.class);
        assertThat(summary).startsWith("WATCH LIST MATCH");
        JsonNode matches = ok(mvc.perform(get("/api/watchlist/matches").with(as(compliance))));
        boolean seen = false;
        for (JsonNode m : matches) {
            seen |= m.get("customer_id").asText().equals(c);
        }
        assertThat(seen).isTrue();

        // One word alone does not match; an unrelated customer does not either.
        String other = person("Eric", "Uwimana");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM watchlist_hits WHERE customer_id = :c", Map.of("c", UUID.fromString(other)),
                Integer.class)).isZero();

        // A pasted list: existing customers are screened at once; screening again finds nothing new.
        String later = person("Jean", tag + " Mugabo");
        JsonNode imported = ok(postAs(compliance, "/api/watchlist/import", Map.of("kind", "PEP", "source", "Internal PEP list",
                "text", "# PEPs\nMugabo " + tag + " Jean; J. Mugabo\n\nAcme " + tag + " Ltd\n")));
        assertThat(imported.get("added").asInt()).isEqualTo(2);
        assertThat(imported.get("matches").asInt()).isGreaterThanOrEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM watchlist_hits WHERE customer_id = :c", Map.of("c", UUID.fromString(later)),
                Integer.class)).isEqualTo(1);
        ok(postAs(compliance, "/api/watchlist/screen", Map.of()));
        assertThat(jdbc.queryForObject("SELECT count(*) FROM aml_alerts WHERE customer_id = :c AND rule = 'WATCHLIST'",
                Map.of("c", UUID.fromString(later)), Integer.class)).isEqualTo(1);

        // Taking an entry off needs a second compliance officer.
        String entry = jdbc.queryForObject("SELECT CAST(id AS text) FROM watchlist WHERE name = :n", Map.of("n", "Acme " + tag + " Ltd"), String.class);
        JsonNode remove = ok(postAs(compliance, "/api/watchlist/" + entry + "/remove", Map.of("reason", "Entered by mistake")));
        postAs(compliance, "/api/approvals/" + remove.get("approval_id").asText() + "/approve", Map.of()).andExpect(status().is4xxClientError());
        approve(compliance2, remove);
        assertThat(jdbc.queryForObject("SELECT active FROM watchlist WHERE id = CAST(:id AS uuid)", Map.of("id", entry), Boolean.class)).isFalse();
    }
}
