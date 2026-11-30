package rw.corebanking;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;

import com.fasterxml.jackson.databind.JsonNode;
import java.math.BigDecimal;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/** Tiered interest (by level and by band), the product's rate history, and withholding tax with exemptions. */
class InterestTest extends AccountTestSupport {

    String product(String code, String method, List<Map<String, String>> tiers) throws Exception {
        Map<String, Object> p = new HashMap<>(Map.of("code", code, "name", "Tiered savings", "line", "SAVINGS", "balance_gl_code", "2020",
                "interest_gl_code", "5010", "tier_method", method, "tiers", tiers));
        approve(finance2, ok(postAs(finance, "/api/products", p)));
        return jdbc.queryForObject("SELECT id::text FROM products WHERE code = :c", Map.of("c", code), String.class);
    }

    BigDecimal aYear(String product, String method, String balance) {
        return jdbc.queryForObject("SELECT interest_a_year(CAST(:p AS uuid), :m, NULL, 0, :b)",
                Map.of("p", product, "m", method, "b", new BigDecimal(balance)), BigDecimal.class);
    }

    @Test
    void tiersPayByLevelOrByBandAndEveryRateIsKept() throws Exception {
        List<Map<String, String>> tiers = List.of(Map.of("from_balance", "0", "rate", "3.65"), Map.of("from_balance", "365000", "rate", "7.3"));
        String band = product("BAND-" + suffix, "BAND", tiers);
        String level = product("LEVEL-" + suffix, "LEVEL", tiers);
        assertThat(aYear(band, "BAND", "730000")).isEqualByComparingTo("39967.5");    // 365,000 at 3.65% + 365,000 at 7.3%
        assertThat(aYear(level, "LEVEL", "730000")).isEqualByComparingTo("53290");    // all of it at 7.3%
        assertThat(aYear(level, "LEVEL", "100000")).isEqualByComparingTo("3650");

        postAs(finance, "/api/products", Map.of("code", "BADT-" + suffix, "name", "Bad tiers", "line", "SAVINGS", "balance_gl_code", "2020",
                "interest_gl_code", "5010", "tier_method", "BAND", "tiers", List.of(Map.of("from_balance", "1000", "rate", "2"))))
                .andExpect(jsonPath("$.code").value("tiers_must_rise_from_zero"));

        JsonNode history = ok(mvc.perform(get("/api/products/" + band + "/rates").with(as(finance))));
        assertThat(history).hasSize(1);
        assertThat(history.get(0).get("tier_method").asText()).isEqualTo("BAND");
        JsonNode listed = null;
        for (JsonNode p : ok(mvc.perform(get("/api/products").with(as(finance))))) {
            if (p.get("id").asText().equals(band)) {
                listed = p;
            }
        }
        assertThat(listed.get("tiers")).hasSize(2);
    }

    String closeWithInterest(String customer) throws Exception {
        String savings = open(customer, "SAV-" + suffix, Map.of());
        String current = open(customer, "CUR-" + suffix, Map.of());
        cashIn(savings, "100000");
        jdbc.update("UPDATE accounts SET accrued_interest = 1000 WHERE id = :id", Map.of("id", UUID.fromString(savings)));
        approve(manager, ok(postAs(officer, "/api/accounts/" + savings + "/close", Map.of("transfer_to", current, "reason", "Moving"))));
        return balance(current);
    }

    @Test
    void withholdingTaxIsTakenFromInterestUnlessTheCustomerIsExempt() throws Exception {
        products();
        String taxed = customer();
        assertThat(closeWithInterest(taxed)).isEqualTo("100850.00");   // 1,000 interest less 15%

        String exempt = customer();
        JsonNode asked = ok(postAs(compliance, "/api/customers/" + exempt + "/tax-exemption", Map.of("exempt", true, "reason", "Pension fund")));
        postAs(compliance, "/api/approvals/" + asked.get("approval_id").asText() + "/approve", Map.of()).andExpect(jsonPath("$.code").exists());
        approve(finance2, asked);
        assertThat(closeWithInterest(exempt)).isEqualTo("101000.00");

        JsonNode report = ok(mvc.perform(get("/api/reports/withholding-tax").with(as(finance))));
        boolean found = false;
        for (JsonNode r : report.get("rows")) {
            if (r.get("tax_rwf").asText().equals("150.00") && r.get("gross").asText().equals("1000.00")) {
                found = true;
            }
        }
        assertThat(found).isTrue();
    }
}
