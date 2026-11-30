package rw.corebanking;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.fasterxml.jackson.databind.JsonNode;
import java.math.BigDecimal;
import java.util.Map;
import org.junit.jupiter.api.Test;
import rw.corebanking.security.Role;
import rw.corebanking.staff.Staff;

/** The BNR return figures come from the ledger and the sub-ledgers, and only finance, audit, compliance and credit management see them. */
class ReturnsTest extends AccountTestSupport {

    @Test
    void returnsAreBuiltFromTheBooks() throws Exception {
        products();
        String c = customer();
        String current = open(c, "CUR-" + suffix, Map.of());
        cashIn(current, "250000000");
        JsonNode p = ok(mvc.perform(get("/api/returns/prudential").with(as(finance))));
        BigDecimal deposits = new BigDecimal(p.get("customer_deposits").asText());
        BigDecimal reconciled = jdbc.queryForObject("""
                SELECT coalesce(sum(l.credit - l.debit), 0) FROM journal_lines l JOIN gl_accounts g ON g.id = l.gl_account_id
                WHERE g.code IN ('2010', '2020', '2030')
                """, Map.of(), BigDecimal.class);
        assertThat(deposits).isGreaterThanOrEqualTo(reconciled);   // plus any foreign-currency deposits in RWF
        assertThat(p.has("capital_adequacy_ratio")).isTrue();

        assertThat(ok(mvc.perform(get("/api/returns/loan-classification").with(as(finance)))).get("by_class")).hasSize(5);
        JsonNode deps = ok(mvc.perform(get("/api/returns/deposits").with(as(finance))));
        assertThat(deps.get("by_size").toString()).contains("100M and above");
        ok(mvc.perform(get("/api/returns/large-exposures").with(as(finance))));
        assertThat(ok(mvc.perform(get("/api/returns/fx-position").with(as(finance)))).get("rows").size()).isGreaterThan(0);

        Staff teller = newStaff(Role.TELLER);
        mvc.perform(get("/api/returns/prudential").with(as(teller))).andExpect(status().isForbidden());
    }
}
