package rw.corebanking;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.fasterxml.jackson.databind.JsonNode;
import java.time.Duration;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import rw.corebanking.calendar.BusinessDateService;
import rw.corebanking.security.Role;
import rw.corebanking.staff.Staff;

/** Overdrafts: approval, drawing down to the limit, debit interest at month end, expiry and excess; the single-obligor limit. */
class OverdraftTest extends AccountTestSupport {

    @Autowired
    BusinessDateService days;

    Staff creditOfficer;
    Staff creditManager;
    Staff ops;

    @BeforeEach
    void lenders() {
        creditOfficer = newStaff(Role.CREDIT_OFFICER);
        creditManager = newStaff(Role.CREDIT_MANAGER);
        ops = newStaff(Role.OPERATIONS);
    }

    @AfterEach
    void standard() {
        jdbc.update("UPDATE bank_calendar SET working_days = '1,2,3,4,5', max_days_ahead = 4, back_value_days = 30", Map.of());
        jdbc.update("UPDATE bank_limits SET single_obligor_limit = 2000000000, transfer_authorise_above = 5000000, cash_authorise_above = 2000000", Map.of());
    }

    LocalDate everyDayWorking() {
        jdbc.update("UPDATE bank_calendar SET working_days = '1,2,3,4,5,6,7', max_days_ahead = 4", Map.of());
        LocalDate p = days.current().date();
        LocalDate s = days.systemDate();
        if (p.isAfter(s)) {
            clock.advance(Duration.ofDays(ChronoUnit.DAYS.between(s, p)));
        }
        return p;
    }

    JsonNode account(String id) throws Exception {
        return ok(mvc.perform(get("/api/accounts/" + id).with(as(officer))));
    }

    String grant(String account, String limit, String rate, LocalDate expiry) throws Exception {
        JsonNode asked = ok(postAs(creditOfficer, "/api/accounts/" + account + "/overdraft",
                Map.of("limit", limit, "rate", rate, "expiry", expiry.toString(), "reason", "Working capital")));
        approve(creditManager, asked);
        return asked.get("approval_id").asText();
    }

    @Test
    void anApprovedOverdraftLetsTheCustomerGoBelowZeroDownToTheLimit() throws Exception {
        products();
        String c = customer();
        String current = open(c, "CUR-" + suffix, Map.of());
        String savings = open(c, "SAV-" + suffix, Map.of());
        cashIn(current, "100000");
        LocalDate today = days.current().date();

        postAs(creditOfficer, "/api/accounts/" + savings + "/overdraft", Map.of("limit", "500000", "rate", "18", "expiry", today.plusDays(90).toString()))
                .andExpect(jsonPath("$.code").value("overdrafts_on_current_accounts"));
        postAs(creditOfficer, "/api/accounts/" + current + "/overdraft", Map.of("limit", "500000", "rate", "18", "expiry", today.plusYears(2).toString()))
                .andExpect(jsonPath("$.code").value("expiry_within_a_year"));
        postAs(officer, "/api/accounts/" + current + "/overdraft", Map.of()).andExpect(status().isForbidden());

        grant(current, "500000", "18", today.plusDays(90));
        assertThat(account(current).get("overdraft_limit").asText()).isEqualTo("500000.00");

        postAs(officer, "/api/transfers", Map.of("from_account_id", current, "to_account_id", savings, "amount", "600001"))
                .andExpect(jsonPath("$.code").value("insufficient_funds"));   // transfer fee 500 too
        ok(postAs(officer, "/api/transfers", Map.of("from_account_id", current, "to_account_id", savings, "amount", "550000")));
        assertThat(balance(current)).isEqualTo("-450000.00");   // 550,000 out, no fee on this product
        JsonNode list = ok(mvc.perform(get("/api/overdrafts").with(as(creditManager))));
        boolean found = false;
        for (JsonNode o : list) {
            if (o.get("id").asText().equals(current)) {
                found = true;
                assertThat(o.get("drawn").asText()).isEqualTo("450000.00");
                assertThat(o.get("excess").asText()).isEqualTo("0.00");
            }
        }
        assertThat(found).isTrue();
        postAs(officer, "/api/accounts/" + current + "/close", Map.of("transfer_to", savings)).andExpect(jsonPath("$.code").value("account_overdrawn"));
    }

    @Test
    void debitInterestIsChargedAtMonthEndAndAnExpiredLimitLeavesAnExcess() throws Exception {
        LocalDate p = everyDayWorking();
        products();
        String c = customer();
        String current = open(c, "CUR-" + suffix, Map.of());
        String savings = open(c, "SAV-" + suffix, Map.of());
        grant(current, "400000", "36.5", p.plusDays(60));
        ok(postAs(officer, "/api/transfers", Map.of("from_account_id", current, "to_account_id", savings, "amount", "365000")));   // 365.00 a day

        LocalDate monthEnd = p.withDayOfMonth(p.lengthOfMonth());
        int n = (int) ChronoUnit.DAYS.between(p, monthEnd) + 1;
        ok(postAs(ops, "/api/business-date/move", Map.of("to", monthEnd.plusDays(1).toString())));
        assertThat(balance(current)).isEqualTo(String.format("-%d.00", 365000 + 365 * n));

        jdbc.update("UPDATE accounts SET overdraft_expiry = :d WHERE id = :id", Map.of("d", monthEnd.plusDays(2), "id", UUID.fromString(current)));
        ok(postAs(ops, "/api/business-date/move", Map.of("to", monthEnd.plusDays(3).toString())));
        JsonNode a = account(current);
        assertThat(a.get("overdraft_limit").asText()).isEqualTo("0.00");
        assertThat(a.get("excess_since").asText()).isEqualTo(monthEnd.plusDays(2).toString());
        postAs(officer, "/api/transfers", Map.of("from_account_id", current, "to_account_id", savings, "amount", "1"))
                .andExpect(jsonPath("$.code").value("insufficient_funds"));
    }

    @Test
    void theSingleObligorLimitCapsWhatOneCustomerMayBorrow() throws Exception {
        products();
        String c = customer();
        String current = open(c, "CUR-" + suffix, Map.of());
        JsonNode asked = ok(mvc.perform(put("/api/bank-limits").with(as(finance)).with(csrf()).contentType(MediaType.APPLICATION_JSON)
                .content(write(Map.of("transfer_authorise_above", "5000000", "cash_authorise_above", "2000000", "single_obligor_limit", "1000000")))));
        approve(finance2, asked);
        assertThat(ok(mvc.perform(get("/api/bank-limits").with(as(officer)))).get("single_obligor_limit").asText()).isEqualTo("1000000.00");

        LocalDate today = days.current().date();
        postAs(creditOfficer, "/api/accounts/" + current + "/overdraft", Map.of("limit", "1000001", "rate", "18", "expiry", today.plusDays(30).toString()))
                .andExpect(jsonPath("$.code").value("single_obligor_limit"));
        grant(current, "1000000", "18", today.plusDays(30));
        JsonNode e = ok(mvc.perform(get("/api/customers/" + c + "/exposure").with(as(creditOfficer))));
        assertThat(e.get("exposure").asText()).isEqualTo("1000000.00");
    }
}
