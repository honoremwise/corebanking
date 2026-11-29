package rw.corebanking;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.fasterxml.jackson.databind.JsonNode;
import java.math.BigDecimal;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.test.web.servlet.ResultActions;
import rw.corebanking.account.AccountLedger;
import rw.corebanking.account.AccountService;
import rw.corebanking.security.Role;
import rw.corebanking.staff.Staff;

class AccountTest extends AccountTestSupport {

    @Test
    void openFundTransferHoldRestrictAndReverse() throws Exception {
        products();
        String c = customer();
        String savings = open(c, "SAV-" + suffix, Map.of());
        String current = open(c, "CUR-" + suffix, Map.of());
        cashIn(savings, "200000");
        assertThat(balance(savings)).isEqualTo("200000.00");

        JsonNode t = ok(postAs(officer, "/api/transfers", Map.of("from_account_id", savings, "to_account_id", current, "amount", "50000",
                "narrative", "School fees")));
        String ref = t.get("ref").asText();
        assertThat(balance(savings)).isEqualTo("149500.00");  // 50,000 and the 500 fee
        assertThat(balance(current)).isEqualTo("50000.00");

        postAs(officer, "/api/transfers", Map.of("from_account_id", savings, "to_account_id", current, "amount", "148600"))
                .andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("insufficient_funds"));  // minimum balance 1,000

        JsonNode hold = ok(postAs(officer, "/api/accounts/" + savings + "/holds", Map.of("amount", "100000", "reason", "Court order 12/2026")));
        assertThat(ok(mvc.perform(get("/api/accounts/" + savings).with(as(officer)))).get("available").asText()).isEqualTo("48500.00");
        postAs(officer, "/api/transfers", Map.of("from_account_id", savings, "to_account_id", current, "amount", "60000"))
                .andExpect(jsonPath("$.code").value("insufficient_funds"));
        approve(manager, ok(postAs(officer, "/api/holds/" + hold.get("id").asText() + "/release", Map.of())));

        approve(compliance, ok(postAs(officer, "/api/accounts/" + current + "/restriction", Map.of("restriction", "NO_DEBITS", "reason", "Fraud check"))));
        postAs(officer, "/api/transfers", Map.of("from_account_id", current, "to_account_id", savings, "amount", "100"))
                .andExpect(jsonPath("$.code").value("account_restricted"));
        approve(compliance, ok(postAs(officer, "/api/accounts/" + current + "/restriction", Map.of("restriction", "NONE", "reason", "Cleared"))));

        postAs(finance, "/api/journal/" + ref + "/reverse", Map.of("reason", "Wrong way")).andExpect(jsonPath("$.code").value("use_account_reversal"));
        approve(manager, ok(postAs(officer, "/api/account-entries/" + ref + "/reverse", Map.of("reason", "Customer cancelled"))));
        assertThat(balance(savings)).isEqualTo("200000.00");  // the 50,000 and the fee back
        assertThat(balance(current)).isEqualTo("0.00");

        jdbc.update("UPDATE bank_limits SET transfer_authorise_above = 10000", Map.of());
        JsonNode big = ok(postAs(officer, "/api/transfers", Map.of("from_account_id", savings, "to_account_id", current, "amount", "20000")));
        assertThat(big.has("approval_id")).isTrue();
        assertThat(balance(current)).isEqualTo("0.00");
        approve(manager, big);
        assertThat(balance(current)).isEqualTo("20000.00");
        assertThat(balance(savings)).isEqualTo("179500.00");

        JsonNode st = ok(mvc.perform(get("/api/accounts/" + savings + "/statement").with(as(officer))));
        assertThat(st.get("entries").size()).isEqualTo(7);  // cash; transfer and fee; their reversal (2); the large transfer and fee
        assertThat(st.get("closing_balance").asText()).isEqualTo("179500.00");
        assertThat(st.get("opening_balance").asText()).isEqualTo("0.00");
    }

    @Test
    void aFixedDepositIsFundedWhenApprovedAndTheGlMatchesTheAccounts() throws Exception {
        products();
        String c = customer();
        String savings = open(c, "SAV-" + suffix, Map.of());
        cashIn(savings, "500000");
        postAs(officer, "/api/accounts", Map.of("customer_id", c, "product_code", "FD-" + suffix, "amount", "50000",
                "funding_account_id", savings)).andExpect(jsonPath("$.code").value("below_min_opening"));
        String fd = open(c, "FD-" + suffix, Map.of("amount", "300000", "funding_account_id", savings, "maturity_instruction", "PAY_OUT"));
        JsonNode d = ok(mvc.perform(get("/api/accounts/" + fd).with(as(officer))));
        assertThat(d.get("balance").asText()).isEqualTo("300000.00");
        assertThat(d.get("interest_rate").asText()).isEqualTo("10.0000");
        assertThat(d.get("maturity_date").asText()).isNotBlank();
        assertThat(balance(savings)).isEqualTo("200000.00");

        for (String gl : List.of("2010", "2020", "2030")) {
            BigDecimal inGl = jdbc.queryForObject("""
                    SELECT coalesce(sum(l.credit - l.debit), 0) FROM journal_lines l JOIN gl_accounts g ON g.id = l.gl_account_id WHERE g.code = :c
                    """, Map.of("c", gl), BigDecimal.class);
            BigDecimal inAccounts = jdbc.queryForObject("""
                    SELECT coalesce(sum(a.balance), 0) FROM accounts a JOIN products p ON p.id = a.product_id JOIN gl_accounts g ON g.id = p.balance_gl_id
                    WHERE g.code = :c
                    """, Map.of("c", gl), BigDecimal.class);
            assertThat(inGl).as("GL " + gl).isEqualByComparingTo(inAccounts);
        }
    }
}
