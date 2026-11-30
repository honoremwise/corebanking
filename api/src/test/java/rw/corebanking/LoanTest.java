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
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import rw.corebanking.account.AccountLedger;
import rw.corebanking.calendar.BusinessDateService;
import rw.corebanking.security.Role;
import rw.corebanking.staff.Staff;

/** Lending: product, application and approval (disbursement), repayments, collection at close of business, arrears and write-off. */
class LoanTest extends AccountTestSupport {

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
    void standardCalendar() {
        jdbc.update("UPDATE bank_calendar SET working_days = '1,2,3,4,5', max_days_ahead = 4, back_value_days = 30", Map.of());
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

    void moveTo(LocalDate to) throws Exception {
        ok(postAs(ops, "/api/business-date/move", Map.of("to", to.toString())));
    }

    String loanProduct() throws Exception {
        String code = "LP-" + suffix;
        Map<String, Object> p = new HashMap<>(Map.of("code", code, "name", "Salary loan", "method", "ANNUITY", "interest_rate", "12",
                "min_amount", "100000", "max_amount", "50000000", "min_term", 1, "max_term", 60, "fee_percent", "2"));
        approve(finance2, ok(postAs(finance, "/api/loan-products", p)));
        return code;
    }

    /** A customer with a current account and an approved, disbursed loan of 1,200,000 over 12 months at 12%. */
    JsonNode disbursed(String account, String customer, String product) throws Exception {
        JsonNode applied = ok(postAs(creditOfficer, "/api/loans", Map.of("customer_id", customer, "product_code", product,
                "account_id", account, "amount", "1200000", "term_months", 12, "purpose", "School fees")));
        postAs(creditOfficer, "/api/approvals/" + applied.get("approval_id").asText() + "/approve", Map.of())
                .andExpect(status().is4xxClientError());
        approve(creditManager, applied);
        return loan(applied.get("id").asText());
    }

    JsonNode loan(String id) throws Exception {
        return ok(mvc.perform(get("/api/loans/" + id).with(as(creditOfficer))));
    }

    static BigDecimal dec(JsonNode n) {
        return new BigDecimal(n.asText());
    }

    void cashOut(String account, String amount) {
        UUID cash = jdbc.queryForObject("SELECT id FROM gl_accounts WHERE code = '1100'", Map.of(), UUID.class);
        UUID branch = jdbc.queryForObject("SELECT branch_id FROM accounts WHERE id = :id", Map.of("id", UUID.fromString(account)), UUID.class);
        ledger.book(new AccountLedger.Booking("Test cash out", "WDL", "CASH", null, branch, officer.id(), null, null,
                List.of(AccountLedger.Leg.debit(UUID.fromString(account), new BigDecimal(amount), null)),
                List.of(new AccountLedger.GlLeg(cash, null, new BigDecimal(amount), null)), true, null));
    }

    void lendingAgrees() throws Exception {
        JsonNode rec = ok(mvc.perform(get("/api/reports/reconciliation").with(as(finance))));
        List<String> lending = new ArrayList<>();
        rec.forEach(r -> {
            if (List.of("1400", "1410", "1490", "2450").contains(r.get("code").asText())) {
                assertThat(r.get("agrees").asBoolean()).as(r.get("code").asText() + " " + r).isTrue();
                lending.add(r.get("code").asText());
            }
        });
        assertThat(lending).containsExactly("1400", "1410", "1490", "2450");
    }

    @Test
    void approvalDisbursesAndRepaymentsPrepayFromTheEnd() throws Exception {
        products();
        String product = loanProduct();
        String c = customer();
        String acct = open(c, "CUR-" + suffix, Map.of());

        JsonNode preview = ok(postAs(creditOfficer, "/api/loans/preview", Map.of("product_code", product, "amount", "1200000", "term_months", 12)));
        assertThat(dec(preview.get("schedule").get(0).get("total"))).isEqualByComparingTo("106618.55");
        assertThat(dec(preview.get("fee"))).isEqualByComparingTo("24000");
        postAs(creditOfficer, "/api/loans", Map.of("customer_id", c, "product_code", product, "account_id", acct, "amount", "99000",
                "term_months", 12, "purpose", "Too small")).andExpect(jsonPath("$.code").value("outside_product_limits"));
        postAs(officer, "/api/loans", Map.of()).andExpect(status().isForbidden());

        JsonNode l = disbursed(acct, c, product);
        assertThat(l.get("status").asText()).isEqualTo("ACTIVE");
        assertThat(dec(l.get("outstanding"))).isEqualByComparingTo("1200000");
        assertThat(l.get("schedule")).hasSize(12);
        assertThat(balance(acct)).isEqualTo("1176000.00");   // less the 2% fee
        lendingAgrees();

        String id = l.get("id").asText();
        ok(postAs(officer, "/api/loans/" + id + "/repayments", Map.of("amount", "105562.88")));   // the whole last instalment
        l = loan(id);
        assertThat(dec(l.get("outstanding"))).isEqualByComparingTo("1094437.12");
        JsonNode last = l.get("schedule").get(11);
        assertThat(dec(last.get("paid_principal"))).isEqualByComparingTo("105562.88");
        assertThat(dec(last.get("interest"))).isEqualByComparingTo("0");   // its interest is not charged

        cashIn(acct, "100000");
        postAs(officer, "/api/loans/" + id + "/repayments", Map.of("amount", dec(l.get("payoff")).add(BigDecimal.ONE)))
                .andExpect(jsonPath("$.code").value("more_than_owed"));
        ok(postAs(officer, "/api/loans/" + id + "/repayments", Map.of("amount", l.get("payoff"))));
        l = loan(id);
        assertThat(l.get("status").asText()).isEqualTo("CLOSED");
        assertThat(dec(l.get("deferred_fee"))).isEqualByComparingTo("0");
        assertThat(balance(acct)).isEqualTo("76000.00");
        lendingAgrees();
    }

    @Test
    void closeOfBusinessCollectsWhatIsDueAndArrearsRaiseTheProvision() throws Exception {
        LocalDate p = everyDayWorking();
        products();
        String product = loanProduct();
        String c = customer();
        String acct = open(c, "CUR-" + suffix, Map.of());
        JsonNode l = disbursed(acct, c, product);
        String id = l.get("id").asText();
        cashOut(acct, "1176000");   // the customer spends it all
        LocalDate due = LocalDate.parse(l.get("schedule").get(0).get("due_date").asText());
        assertThat(due).isEqualTo(p.plusMonths(1));

        moveTo(due.plusDays(1));   // the first instalment fell due; nothing to collect
        l = loan(id);
        assertThat(l.get("schedule").get(0).get("interest_recognised").asBoolean()).isTrue();
        assertThat(dec(l.get("due_now"))).isEqualByComparingTo("106618.55");
        assertThat(l.get("class").asText()).isEqualTo("NORMAL");
        assertThat(dec(l.get("provision"))).isEqualByComparingTo("12000");   // 1% of 1,200,000
        lendingAgrees();

        moveTo(due.plusDays(32));   // 31 days past due
        l = loan(id);
        assertThat(l.get("days_past_due").asInt()).isEqualTo(31);
        assertThat(l.get("class").asText()).isEqualTo("WATCH");
        assertThat(dec(l.get("provision"))).isEqualByComparingTo("36000");   // 3%

        cashIn(acct, "50000");   // part of what is due
        moveTo(due.plusDays(33));
        l = loan(id);
        assertThat(dec(l.get("schedule").get(0).get("paid_interest"))).isEqualByComparingTo("12000");
        assertThat(dec(l.get("schedule").get(0).get("paid_principal"))).isEqualByComparingTo("38000");
        assertThat(balance(acct)).isEqualTo("0.00");

        cashIn(acct, "200000");   // the rest of the first instalment and the second, which fell due a month after it
        moveTo(due.plusDays(34));
        l = loan(id);
        assertThat(l.get("days_past_due").asInt()).isZero();
        assertThat(l.get("class").asText()).isEqualTo("NORMAL");
        assertThat(balance(acct)).isEqualTo("36762.90");   // 200,000 - 56,618.55 - 106,618.55
        List<String> kinds = new ArrayList<>();
        l.get("events").forEach(e -> kinds.add(e.get("kind").asText()));
        assertThat(kinds).contains("DISBURSEMENT", "FEE", "INTEREST_DUE", "FEE_EARNED", "REPAYMENT", "PROVISION");
        lendingAgrees();

        JsonNode portfolio = ok(mvc.perform(get("/api/loans/portfolio").with(as(creditManager))));
        assertThat(portfolio.get("classes")).hasSize(5);

        JsonNode asked = ok(postAs(creditManager, "/api/loans/" + id + "/write-off", Map.of("reason", "Test write-off")));
        postAs(creditManager, "/api/approvals/" + asked.get("approval_id").asText() + "/approve", Map.of()).andExpect(status().is4xxClientError());
        approve(finance, asked);
        l = loan(id);
        assertThat(l.get("status").asText()).isEqualTo("WRITTEN_OFF");
        assertThat(dec(l.get("outstanding"))).isEqualByComparingTo("0");
        lendingAgrees();
    }

    @Test
    void lossClassesAreChangedOnlyWithASecondFinanceOfficer() throws Exception {
        List<Map<String, Object>> classes = new ArrayList<>();
        ok(mvc.perform(get("/api/loan-classes").with(as(finance)))).forEach(k -> classes.add(new HashMap<>(Map.of("code", k.get("code").asText(),
                "min_days_past_due", k.get("min_days_past_due").asInt(), "provision_percent", k.get("provision_percent").asText()))));
        assertThat(classes).hasSize(5);
        classes.get(1).put("min_days_past_due", 0);
        mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put("/api/loan-classes").with(as(finance))
                .with(org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf())
                .contentType(org.springframework.http.MediaType.APPLICATION_JSON).content(write(classes)))
                .andExpect(jsonPath("$.code").value("days_must_increase"));
    }
}
