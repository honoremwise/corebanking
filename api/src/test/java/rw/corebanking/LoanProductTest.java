package rw.corebanking;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;

import com.fasterxml.jackson.databind.JsonNode;
import java.math.BigDecimal;
import java.time.Duration;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import rw.corebanking.calendar.BusinessDateService;
import rw.corebanking.security.Role;
import rw.corebanking.staff.Staff;

/** A loan product with its own GLs and its own classes and provision rates; changing and retiring it. */
class LoanProductTest extends AccountTestSupport {

    @Autowired
    BusinessDateService days;

    @AfterEach
    void standardCalendar() {
        jdbc.update("UPDATE bank_calendar SET working_days = '1,2,3,4,5', max_days_ahead = 4, back_value_days = 30", Map.of());
    }

    void glAccount(String code, String name, String type, String parent) {
        jdbc.update("""
                INSERT INTO gl_accounts (id, code, name, type, currency, parent_id, postable, manual_posting)
                SELECT gen_random_uuid(), :c, :n, :t, 'RWF', id, true, false FROM gl_accounts WHERE code = :p
                """, Map.of("c", code, "n", name, "t", type, "p", parent));
    }

    BigDecimal gl(String code) {
        return jdbc.queryForObject("""
                SELECT coalesce(sum(l.debit - l.credit), 0) FROM journal_lines l JOIN gl_accounts g ON g.id = l.gl_account_id WHERE g.code = :c
                """, Map.of("c", code), BigDecimal.class);
    }

    @Test
    void aProductBooksToItsOwnGlsAndClassifiesByItsOwnClasses() throws Exception {
        String loans = "14" + suffix;
        String income = "40" + suffix;
        String provisions = "19" + suffix;
        glAccount(loans, "SME loans", "ASSET", "1");
        glAccount(income, "SME loan interest", "INCOME", "4");
        glAccount(provisions, "SME loan provisions", "ASSET", "1");
        List<Map<String, Object>> classes = List.of(
                Map.of("code", "NORMAL", "min_days_past_due", 0, "provision_percent", "2"),
                Map.of("code", "WATCH", "min_days_past_due", 15, "provision_percent", "10"),
                Map.of("code", "SUBSTANDARD", "min_days_past_due", 60, "provision_percent", "25"),
                Map.of("code", "DOUBTFUL", "min_days_past_due", 120, "provision_percent", "60"),
                Map.of("code", "LOSS", "min_days_past_due", 180, "provision_percent", "100"));
        String code = "SME-" + suffix;
        Map<String, Object> product = new HashMap<>(Map.of("code", code, "name", "SME loan", "method", "ANNUITY", "interest_rate", "12",
                "min_amount", "100000", "max_amount", "50000000", "min_term", 1, "max_term", 60, "fee_percent", "0"));
        product.put("gls", Map.of("loans", income));
        product.put("classes", classes);
        postAs(finance, "/api/loan-products", product).andExpect(jsonPath("$.code").value("wrong_gl_type_asset"));
        product.put("gls", Map.of("loans", loans, "interest_income", income, "provision", provisions));
        approve(finance2, ok(postAs(finance, "/api/loan-products", product)));

        Staff ops = newStaff(Role.OPERATIONS);
        Staff co = newStaff(Role.CREDIT_OFFICER);
        Staff cm = newStaff(Role.CREDIT_MANAGER);
        jdbc.update("UPDATE bank_calendar SET working_days = '1,2,3,4,5,6,7', max_days_ahead = 4", Map.of());
        LocalDate p = days.current().date();
        LocalDate s = days.systemDate();
        if (p.isAfter(s)) {
            clock.advance(Duration.ofDays(ChronoUnit.DAYS.between(s, p)));
        }
        products();
        String c = customer();
        String acct = open(c, "CUR-" + suffix, Map.of());
        BigDecimal bankLoans = gl("1400");
        JsonNode applied = ok(postAs(co, "/api/loans", Map.of("customer_id", c, "product_code", code, "account_id", acct,
                "amount", "1200000", "term_months", 12, "purpose", "Stock", "sector", "TRADE")));
        approve(cm, applied);
        assertThat(gl(loans)).isEqualByComparingTo("1200000");
        assertThat(gl("1400")).isEqualByComparingTo(bankLoans);   // nothing on the bank's loans GL

        UUID branch = jdbc.queryForObject("SELECT branch_id FROM accounts WHERE id = CAST(:a AS uuid)", Map.of("a", acct), UUID.class);
        UUID cash = jdbc.queryForObject("SELECT id FROM gl_accounts WHERE code = '1100'", Map.of(), UUID.class);
        ledger.book(new rw.corebanking.account.AccountLedger.Booking("Spent", "WDL", "CASH", null, branch, officer.id(), null, null,
                List.of(rw.corebanking.account.AccountLedger.Leg.debit(UUID.fromString(acct), new BigDecimal("1200000"), null)),
                List.of(new rw.corebanking.account.AccountLedger.GlLeg(cash, null, new BigDecimal("1200000"), null)), true, null));
        LocalDate due = p.plusMonths(1);
        ok(postAs(ops, "/api/business-date/move", Map.of("to", due.plusDays(17).toString())));   // 16 days late
        JsonNode loan = ok(mvc.perform(get("/api/loans/" + applied.get("id").asText()).with(as(co))));
        assertThat(loan.get("class").asText()).isEqualTo("WATCH");                 // the product's own 15 days, not the bank's 31
        assertThat(new BigDecimal(loan.get("provision").asText())).isEqualByComparingTo("120000");   // its own 10%
        assertThat(gl(provisions)).isEqualByComparingTo("-120000");
        assertThat(gl(income)).isLessThan(BigDecimal.ZERO);                        // interest earned on the product's own income GL

        JsonNode rec = ok(mvc.perform(get("/api/reports/reconciliation").with(as(finance))));
        int seen = 0;
        for (JsonNode r : rec) {
            if (r.get("code").asText().equals(loans) || r.get("code").asText().equals(provisions)) {
                seen++;
                assertThat(r.get("agrees").asBoolean()).as(r.toString()).isTrue();
            }
        }
        assertThat(seen).isEqualTo(2);

        Map<String, Object> change = new HashMap<>(product);
        change.put("gls", Map.of("interest_income", income, "provision", provisions));
        mvc.perform(put("/api/loan-products/" + code).with(as(finance)).with(csrf()).contentType(MediaType.APPLICATION_JSON).content(write(change)))
                .andExpect(jsonPath("$.code").value("gl_locked"));
        change.put("gls", Map.of("loans", loans, "interest_income", income, "provision", provisions));
        change.put("status", "RETIRED");
        approve(finance2, ok(mvc.perform(put("/api/loan-products/" + code).with(as(finance)).with(csrf()).contentType(MediaType.APPLICATION_JSON)
                .content(write(change)))));
        postAs(co, "/api/loans", Map.of("customer_id", c, "product_code", code, "account_id", acct, "amount", "500000", "term_months", 6,
                "purpose", "More")).andExpect(jsonPath("$.code").value("unknown_product"));
    }
}
