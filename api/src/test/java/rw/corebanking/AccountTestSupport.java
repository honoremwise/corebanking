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

abstract class AccountTestSupport extends BaseTest {

    @Autowired
    NamedParameterJdbcTemplate jdbc;
    @Autowired
    AccountLedger ledger;

    Staff finance;
    Staff finance2;
    Staff officer;
    Staff manager;
    Staff compliance;
    String suffix;

    @BeforeEach
    void people() {
        finance = newStaff(Role.FINANCE);
        finance2 = newStaff(Role.FINANCE);
        officer = newStaff(Role.CUSTOMER_SERVICE);
        manager = newStaff(Role.BRANCH_MANAGER);
        compliance = newStaff(Role.COMPLIANCE);
        suffix = String.valueOf(ThreadLocalRandom.current().nextInt(1000, 9999));
        jdbc.update("UPDATE bank_limits SET transfer_authorise_above = 5000000", Map.of());
    }

    ResultActions postAs(Staff s, String url, Object body) throws Exception {
        return mvc.perform(post(url).with(as(s)).with(csrf()).contentType(MediaType.APPLICATION_JSON).content(write(body)));
    }

    JsonNode ok(ResultActions r) throws Exception {
        return body(r.andExpect(status().is2xxSuccessful()).andReturn());
    }

    void approve(Staff checker, JsonNode asked) throws Exception {
        ok(postAs(checker, "/api/approvals/" + asked.get("approval_id").asText() + "/approve", Map.of()));
    }

    /** A charge and three products, each approved by a second finance officer. */
    void products() throws Exception {
        Map<String, Object> fee = new HashMap<>(Map.of("code", "TRF-FEE-" + suffix, "name", "Transfer fee", "kind", "TRANSACTION",
                "event", "TRANSFER_OUT", "flat_amount", "500", "income_gl_code", "4100"));
        approve(finance2, ok(postAs(finance, "/api/charges", fee)));
        Map<String, Object> savings = new HashMap<>(Map.of("code", "SAV-" + suffix, "name", "Test savings", "line", "SAVINGS",
                "balance_gl_code", "2020", "interest_gl_code", "5010", "interest_rate", "5", "min_balance", "1000"));
        savings.put("charge_codes", List.of("TRF-FEE-" + suffix));
        JsonNode asked = ok(postAs(finance, "/api/products", savings));
        postAs(finance, "/api/approvals/" + asked.get("approval_id").asText() + "/approve", Map.of()).andExpect(status().isConflict());
        approve(finance2, asked);
        approve(finance2, ok(postAs(finance, "/api/products", Map.of("code", "CUR-" + suffix, "name", "Test current", "line", "CURRENT",
                "balance_gl_code", "2010"))));
        approve(finance2, ok(postAs(finance, "/api/products", Map.of("code", "FD-" + suffix, "name", "Test 90-day deposit",
                "line", "FIXED_DEPOSIT", "balance_gl_code", "2030", "interest_gl_code", "5010", "interest_rate", "10",
                "term_days", 90, "min_opening", "100000"))));
        postAs(finance, "/api/products", Map.of("code", "BAD-" + suffix, "name", "Wrong GL", "line", "SAVINGS", "balance_gl_code", "1600"))
                .andExpect(jsonPath("$.code").value("wrong_gl_type_liability"));
    }

    String customer() throws Exception {
        UUID branch = UUID.randomUUID();
        jdbc.update("INSERT INTO branches (id, code, name) VALUES (:id, :code, 'Accounts branch')", new MapSqlParameterSource()
                .addValue("id", branch).addValue("code", "A" + ThreadLocalRandom.current().nextInt(100000, 999999)));
        Map<String, Object> c = new HashMap<>();
        c.put("type", "INDIVIDUAL");
        c.put("branch_id", branch.toString());
        c.put("first_name", "Claudine");
        c.put("last_name", "Ingabire");
        c.put("date_of_birth", "1988-01-01");
        c.put("nationality", "RW");
        c.put("id_type", "NATIONAL_ID");
        c.put("id_number", "11988" + String.format("%011d", ThreadLocalRandom.current().nextLong(1, 99_999_999_999L)));
        c.put("source_of_funds", "Salary");
        JsonNode opened = ok(postAs(officer, "/api/customers", c));
        approve(compliance, opened);
        return opened.get("id").asText();
    }

    String open(String customer, String product, Map<String, Object> extra) throws Exception {
        Map<String, Object> in = new HashMap<>(extra);
        in.put("customer_id", customer);
        in.put("product_code", product);
        JsonNode asked = ok(postAs(officer, "/api/accounts", in));
        assertThat(AccountService.validNumber(asked.get("number").asText())).isTrue();
        approve(manager, asked);
        return asked.get("id").asText();
    }

    void cashIn(String account, String amount) {
        UUID cash = jdbc.queryForObject("SELECT id FROM gl_accounts WHERE code = '1020'", Map.of(), UUID.class);
        UUID branch = jdbc.queryForObject("SELECT branch_id FROM accounts WHERE id = :id", Map.of("id", UUID.fromString(account)), UUID.class);
        ledger.book(new AccountLedger.Booking("Test cash", "DEP", "CASH", null, branch, officer.id(), null, null,
                List.of(AccountLedger.Leg.credit(UUID.fromString(account), new BigDecimal(amount), null)),
                List.of(new AccountLedger.GlLeg(cash, new BigDecimal(amount), null, null)), true, null));
    }

    String balance(String account) throws Exception {
        return ok(mvc.perform(get("/api/accounts/" + account).with(as(officer)))).get("balance").asText();
    }

}
