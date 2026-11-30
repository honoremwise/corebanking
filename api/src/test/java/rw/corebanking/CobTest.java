package rw.corebanking;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;

import java.time.Duration;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import rw.corebanking.calendar.BusinessDateService;
import rw.corebanking.security.Role;
import rw.corebanking.staff.Staff;

/** Close of business on accounts: interest, month-end capitalisation and charges, deposit maturity, dormancy. */
class CobTest extends AccountTestSupport {

    @Autowired
    BusinessDateService days;

    Staff ops;

    @AfterEach
    void standardCalendar() {
        jdbc.update("UPDATE bank_calendar SET working_days = '1,2,3,4,5', max_days_ahead = 4, back_value_days = 30", Map.of());
    }

    /** Every day a working day; the processing date moved to {@code to} (test mode). */
    LocalDate moveTo(LocalDate to) throws Exception {
        if (to.isAfter(days.current().date())) {
            ok(postAs(ops, "/api/business-date/move", Map.of("to", to.toString())));
        }
        return days.current().date();
    }

    LocalDate start() {
        jdbc.update("UPDATE bank_calendar SET working_days = '1,2,3,4,5,6,7', max_days_ahead = 4", Map.of());
        ops = newStaff(Role.OPERATIONS);
        LocalDate p = days.current().date();
        LocalDate s = days.systemDate();
        if (p.isAfter(s)) {
            clock.advance(Duration.ofDays(ChronoUnit.DAYS.between(s, p)));
        }
        return p;
    }

    @Test
    void interestIsAddedAndTheMonthlyChargeTakenAtMonthEnd() throws Exception {
        LocalDate p = start();
        approve(finance2, ok(postAs(finance, "/api/charges", Map.of("code", "MAINT-" + suffix, "name", "Maintenance fee", "kind", "MONTHLY",
                "flat_amount", "1000", "income_gl_code", "4100"))));
        Map<String, Object> savings = new HashMap<>(Map.of("code", "SAVI-" + suffix, "name", "Interest savings", "line", "SAVINGS",
                "balance_gl_code", "2020", "interest_gl_code", "5010", "interest_rate", "3.65"));
        savings.put("charge_codes", List.of("MAINT-" + suffix));
        approve(finance2, ok(postAs(finance, "/api/products", savings)));
        String c = customer();
        String acct = open(c, "SAVI-" + suffix, Map.of());
        cashIn(acct, "1000000");  // 1,000,000 at 3.65% = 100.00 a day

        LocalDate monthEnd = p.withDayOfMonth(p.lengthOfMonth());
        int days = (int) ChronoUnit.DAYS.between(p, monthEnd) + 1;  // p .. month end, each closed
        moveTo(monthEnd.plusDays(1));
        assertThat(balance(acct)).isEqualTo(String.format("%d.00", 1000000 + 85 * days - 1000));   // 15% withholding tax on the interest
        var st = ok(mvc.perform(get("/api/accounts/" + acct + "/statement").param("from", p.toString())
                .param("to", monthEnd.toString()).with(as(officer))));
        List<String> codes = new java.util.ArrayList<>();
        st.get("entries").forEach(e -> codes.add(e.get("code").asText()));
        assertThat(codes).containsExactly("DEP", "INT", "CHG");
    }

    @Test
    void aFixedDepositIsPaidOutAtMaturityWithItsInterest() throws Exception {
        LocalDate p = start();
        approve(finance2, ok(postAs(finance, "/api/products", Map.of("code", "CURX-" + suffix, "name", "Plain current", "line", "CURRENT",
                "balance_gl_code", "2010"))));
        approve(finance2, ok(postAs(finance, "/api/products", Map.of("code", "FD7-" + suffix, "name", "7-day deposit", "line", "FIXED_DEPOSIT",
                "balance_gl_code", "2030", "interest_gl_code", "5010", "interest_rate", "10", "term_days", 7))));
        String c = customer();
        String current = open(c, "CURX-" + suffix, Map.of());
        cashIn(current, "500000");
        String fd = open(c, "FD7-" + suffix, Map.of("amount", "365000", "funding_account_id", current));  // 100.00 a day
        assertThat(balance(current)).isEqualTo("135000.00");
        moveTo(p.plusDays(8));
        assertThat(balance(current)).isEqualTo(String.format("%d.00", 135000 + 365000 + 595));  // 7 days at 100.00, less 15% withholding tax
        assertThat(ok(mvc.perform(get("/api/accounts/" + fd).with(as(officer)))).get("status").asText()).isEqualTo("CLOSED");
    }

    @Test
    void anAccountWithoutActivityBecomesDormantAndCustomersCannotTakeMoneyOut() throws Exception {
        LocalDate p = start();
        approve(finance2, ok(postAs(finance, "/api/products", Map.of("code", "DRM-" + suffix, "name", "Dormant after 30", "line", "CURRENT",
                "balance_gl_code", "2010", "dormant_after_days", 30))));
        String c = customer();
        String a = open(c, "DRM-" + suffix, Map.of());
        String b = open(c, "DRM-" + suffix, Map.of());
        cashIn(a, "10000");
        moveTo(p.plusDays(32));
        assertThat(ok(mvc.perform(get("/api/accounts/" + a).with(as(officer)))).get("status").asText()).isEqualTo("DORMANT");
        postAs(officer, "/api/transfers", Map.of("from_account_id", a, "to_account_id", b, "amount", "100"))
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath("$.code").value("account_dormant"));
        approve(manager, ok(postAs(officer, "/api/accounts/" + a + "/reactivate", Map.of("reason", "Customer came in"))));
        ok(postAs(officer, "/api/transfers", Map.of("from_account_id", a, "to_account_id", b, "amount", "100")));
    }
}
