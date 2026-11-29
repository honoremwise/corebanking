package rw.corebanking;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;

import com.fasterxml.jackson.databind.JsonNode;
import java.math.BigDecimal;
import java.util.EnumSet;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;
import org.junit.jupiter.api.Test;
import rw.corebanking.security.Role;
import rw.corebanking.staff.Staff;

/** Vault, till, customers' cash, and the till closed with a shortage; the GL agrees with vaults and tills. */
class TellerTest extends AccountTestSupport {

    Staff at(UUID branch, Role role) {
        String u = "t" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        return staffService.create(u, "Test " + u, null, branch, EnumSet.of(role), PASSWORD, false, "test");
    }

    String vault(Staff s) throws Exception {
        return ok(mvc.perform(get("/api/teller").with(as(s)))).get("vault").asText();
    }

    @Test
    void cashFromTheVaultThroughATillAndBack() throws Exception {
        UUID branch = UUID.randomUUID();
        jdbc.update("INSERT INTO branches (id, code, name) VALUES (:id, :code, 'Cash branch')",
                new org.springframework.jdbc.core.namedparam.MapSqlParameterSource().addValue("id", branch)
                        .addValue("code", "C" + ThreadLocalRandom.current().nextInt(100000, 999999)));
        Staff head = at(branch, Role.HEAD_TELLER);
        Staff teller = at(branch, Role.TELLER);
        Staff branchManager = at(branch, Role.BRANCH_MANAGER);
        jdbc.update("UPDATE bank_limits SET cash_authorise_above = 2000000", Map.of());

        approve(branchManager, ok(postAs(head, "/api/teller/vault", Map.of("direction", "IN", "amount", "10000000"))));
        assertThat(vault(head)).isEqualTo("10000000.00");
        postAs(teller, "/api/teller/deposit", Map.of("account_number", "1", "amount", "1")).andExpect(jsonPath("$.code").value("till_not_open"));
        approve(head, ok(postAs(teller, "/api/teller/till/open", Map.of("amount", "1000000"))));
        assertThat(vault(head)).isEqualTo("9000000.00");

        products();
        String c = customer();
        String acct = open(c, "SAV-" + suffix, Map.of());
        String number = ok(mvc.perform(get("/api/accounts/" + acct).with(as(officer)))).get("number").asText();
        ok(postAs(teller, "/api/teller/deposit", Map.of("account_number", number, "amount", "300000")));
        ok(postAs(teller, "/api/teller/withdrawal", Map.of("account_number", number, "amount", "50000")));
        assertThat(balance(acct)).isEqualTo("250000.00");
        postAs(teller, "/api/teller/withdrawal", Map.of("account_number", number, "amount", "1000000")).andExpect(jsonPath("$.code").value("insufficient_funds"));

        jdbc.update("UPDATE bank_limits SET cash_authorise_above = 100000", Map.of());
        JsonNode big = ok(postAs(teller, "/api/teller/deposit", Map.of("account_number", number, "amount", "200000")));
        assertThat(balance(acct)).isEqualTo("250000.00");
        approve(head, big);
        assertThat(balance(acct)).isEqualTo("450000.00");
        JsonNode desk = ok(mvc.perform(get("/api/teller").with(as(teller))));
        assertThat(desk.get("till").get("balance").asText()).isEqualTo("1450000.00");

        approve(head, ok(postAs(teller, "/api/teller/till/close", Map.of("counted", "1449000"))));  // 1,000 short
        assertThat(vault(head)).isEqualTo("10449000.00");
        BigDecimal shortages = jdbc.queryForObject("""
                SELECT coalesce(sum(l.debit - l.credit), 0) FROM journal_lines l JOIN gl_accounts g ON g.id = l.gl_account_id WHERE g.code = '5400'
                """, Map.of(), BigDecimal.class);
        assertThat(shortages).isEqualByComparingTo("1000");

        Staff fin = newStaff(Role.FINANCE);
        JsonNode rec = ok(mvc.perform(get("/api/reports/reconciliation").with(as(fin))));
        rec.forEach(r -> assertThat(r.get("agrees").asBoolean()).as(r.get("code").asText() + " " + r.get("what").asText()).isTrue());
        JsonNode bs = ok(mvc.perform(get("/api/reports/balance-sheet").with(as(fin))));
        assertThat(bs.get("balanced").asBoolean()).isTrue();
    }
}
