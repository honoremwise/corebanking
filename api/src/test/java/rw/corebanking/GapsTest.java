package rw.corebanking;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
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
import java.util.concurrent.ThreadLocalRandom;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import rw.corebanking.calendar.BusinessDateService;
import rw.corebanking.security.Role;
import rw.corebanking.staff.Staff;

/** Foreign-currency deposits and charges, foreign cash at the till, interest in suspense, and returns as at a past date. */
class GapsTest extends AccountTestSupport {

    @Autowired
    BusinessDateService days;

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

    BigDecimal gl(String code) {
        return jdbc.queryForObject("""
                SELECT coalesce(sum(l.debit - l.credit), 0) FROM journal_lines l JOIN gl_accounts g ON g.id = l.gl_account_id WHERE g.code = :c
                """, Map.of("c", code), BigDecimal.class);
    }

    void usdRates() throws Exception {
        approve(finance2, ok(postAs(finance, "/api/exchange-rates", Map.of("rates",
                List.of(Map.of("currency", "USD", "buy", "1310", "mid", "1330", "sell", "1350"))))));
    }

    void reconciles(String... codes) throws Exception {
        JsonNode rec = ok(mvc.perform(get("/api/reports/reconciliation").with(as(finance))));
        for (String code : codes) {
            boolean seen = false;
            for (JsonNode r : rec) {
                if (r.get("code").asText().equals(code)) {
                    seen = true;
                    assertThat(r.get("agrees").asBoolean()).as(code + " " + r).isTrue();
                }
            }
            assertThat(seen).as(code).isTrue();
        }
    }

    @Test
    void dollarDepositsEarnInterestAndDollarAccountsPayChargesSetInRwf() throws Exception {
        Staff ops = newStaff(Role.OPERATIONS);
        LocalDate p = everyDayWorking();
        usdRates();
        products();
        approve(finance2, ok(postAs(finance, "/api/charges", Map.of("code", "USDF-" + suffix, "name", "Transfer fee", "kind", "TRANSACTION",
                "event", "TRANSFER_OUT", "flat_amount", "1330", "percent", "0", "income_gl_code", "4100"))));
        approve(finance2, ok(postAs(finance, "/api/products", Map.of("code", "USDC-" + suffix, "name", "Dollar current", "line", "CURRENT",
                "currency", "USD", "balance_gl_code", "2010-USD", "charge_codes", List.of("USDF-" + suffix)))));
        approve(finance2, ok(postAs(finance, "/api/products", Map.of("code", "USDD-" + suffix, "name", "Dollar deposit", "line", "FIXED_DEPOSIT",
                "currency", "USD", "balance_gl_code", "2020-USD", "interest_gl_code", "5010", "interest_rate", "36.5", "term_days", 7))));

        String c = customer();
        String usd = open(c, "USDC-" + suffix, Map.of());
        String usd2 = open(c, "USDC-" + suffix, Map.of());
        String rwf = open(c, "CUR-" + suffix, Map.of());
        cashIn(rwf, "2700000");
        ok(postAs(officer, "/api/fx/exchange", Map.of("from_account_id", rwf, "to_account_id", usd, "amount", "2700000")));   // 2,000.00 USD
        assertThat(balance(usd)).isEqualTo("2000.00");

        BigDecimal fees = gl("4100");
        ok(postAs(officer, "/api/transfers", Map.of("from_account_id", usd, "to_account_id", usd2, "amount", "100")));
        assertThat(balance(usd)).isEqualTo("1899.00");                      // 100 + the 1,330 RWF fee as 1.00 USD
        assertThat(gl("4100").subtract(fees)).isEqualByComparingTo("-1330");

        Map<String, Object> fd = new HashMap<>(Map.of("customer_id", c, "product_code", "USDD-" + suffix, "amount", "1000",
                "funding_account_id", rwf));
        postAs(officer, "/api/accounts", fd).andExpect(jsonPath("$.code").value("deposit_currency_mismatch"));
        fd.put("funding_account_id", usd);
        JsonNode opened = ok(postAs(officer, "/api/accounts", fd));
        approve(manager, opened);
        assertThat(balance(usd)).isEqualTo("899.00");

        ok(postAs(ops, "/api/business-date/move", Map.of("to", p.plusDays(8).toString())));
        // 7 days at 1.00 USD a day, less 15% withholding tax.
        assertThat(balance(usd)).isEqualTo("1904.95");
        BigDecimal tax = jdbc.queryForObject("SELECT sum(tax) FROM withholding_tax WHERE account_id = :a AND currency = 'USD'",
                Map.of("a", UUID.fromString(opened.get("id").asText())), BigDecimal.class);
        assertThat(tax).isEqualByComparingTo("1.05");
    }

    @Test
    void dollarsAreKeptInTheVaultAndTillsSeparately() throws Exception {
        usdRates();
        jdbc.update("UPDATE bank_limits SET cash_authorise_above = 2000000", Map.of());
        UUID branch = UUID.randomUUID();
        jdbc.update("INSERT INTO branches (id, code, name) VALUES (:id, :code, 'Dollar branch')",
                new org.springframework.jdbc.core.namedparam.MapSqlParameterSource().addValue("id", branch)
                        .addValue("code", "D" + ThreadLocalRandom.current().nextInt(100000, 999999)));
        Staff head = staffService.create("h" + suffix + "u", "Head", null, branch, java.util.Set.of("HEAD_TELLER"), PASSWORD, false, "test");
        Staff teller = staffService.create("t" + suffix + "u", "Teller", null, branch, java.util.Set.of("TELLER"), PASSWORD, false, "test");
        Staff bm = staffService.create("b" + suffix + "u", "Manager", null, branch, java.util.Set.of("BRANCH_MANAGER"), PASSWORD, false, "test");

        approve(bm, ok(postAs(head, "/api/teller/vault", Map.of("direction", "IN", "amount", "1000", "currency", "USD"))));
        approve(head, ok(postAs(teller, "/api/teller/till/open", Map.of("amount", "0", "foreign", Map.of("USD", "500")))));

        approve(finance2, ok(postAs(finance, "/api/products", Map.of("code", "USDT-" + suffix, "name", "Dollar current", "line", "CURRENT",
                "currency", "USD", "balance_gl_code", "2010-USD"))));
        String c = customer();
        String usd = open(c, "USDT-" + suffix, Map.of());
        String number = ok(mvc.perform(get("/api/accounts/" + usd).with(as(officer)))).get("number").asText();
        ok(postAs(teller, "/api/teller/deposit", Map.of("account_number", number, "amount", "200")));
        ok(postAs(teller, "/api/teller/withdrawal", Map.of("account_number", number, "amount", "50")));
        assertThat(balance(usd)).isEqualTo("150.00");
        JsonNode desk = ok(mvc.perform(get("/api/teller").with(as(teller))));
        assertThat(desk.get("till_foreign").get(0).get("balance").asText()).isEqualTo("650.00");
        reconciles("1010-USD", "1020-USD");

        postAs(teller, "/api/teller/till/close", Map.of("counted", "0")).andExpect(jsonPath("$.code").value("count_every_currency"));
        BigDecimal shortages = gl("5400");
        approve(head, ok(postAs(teller, "/api/teller/till/close", Map.of("counted", "0", "foreign_counted", Map.of("USD", "649")))));
        assertThat(gl("5400").subtract(shortages)).isEqualByComparingTo("1330");   // 1 USD short, at the mid rate
        JsonNode vault = ok(mvc.perform(get("/api/teller").with(as(head)))).get("vault_foreign");
        assertThat(vault.get(0).get("balance").asText()).isEqualTo("1149.00");
        reconciles("1010-USD", "1020-USD");
    }

    @Test
    void interestOnANonPerformingLoanWaitsInSuspenseUntilPaidAndPastReturnsUseThatDay() throws Exception {
        Staff ops = newStaff(Role.OPERATIONS);
        Staff co = newStaff(Role.CREDIT_OFFICER);
        Staff cm = newStaff(Role.CREDIT_MANAGER);
        LocalDate p = everyDayWorking();
        products();
        approve(finance2, ok(postAs(finance, "/api/loan-products", Map.of("code", "LPS-" + suffix, "name", "Test loan", "method", "ANNUITY",
                "interest_rate", "12", "min_amount", "100000", "max_amount", "50000000", "min_term", 1, "max_term", 60, "fee_percent", "0"))));
        String c = customer();
        String acct = open(c, "CUR-" + suffix, Map.of());
        JsonNode applied = ok(postAs(co, "/api/loans", Map.of("customer_id", c, "product_code", "LPS-" + suffix, "account_id", acct,
                "amount", "1200000", "term_months", 12, "purpose", "Test", "sector", "TRADE")));
        approve(cm, applied);
        String id = applied.get("id").asText();
        UUID branch = jdbc.queryForObject("SELECT branch_id FROM accounts WHERE id = CAST(:a AS uuid)", Map.of("a", acct), UUID.class);
        UUID cash = jdbc.queryForObject("SELECT id FROM gl_accounts WHERE code = '1100'", Map.of(), UUID.class);
        ledger.book(new rw.corebanking.account.AccountLedger.Booking("Spent", "WDL", "CASH", null, branch, officer.id(), null, null,
                List.of(rw.corebanking.account.AccountLedger.Leg.debit(UUID.fromString(acct), new BigDecimal("1200000"), null)),
                List.of(new rw.corebanking.account.AccountLedger.GlLeg(cash, null, new BigDecimal("1200000"), null)), true, null));

        LocalDate due = p.plusMonths(1);
        ok(postAs(ops, "/api/business-date/move", Map.of("to", due.plusDays(1).toString())));
        LocalDate performingDay = due;
        ok(postAs(ops, "/api/business-date/move", Map.of("to", due.plusDays(93).toString())));   // 92 days late: substandard
        JsonNode loan = ok(mvc.perform(get("/api/loans/" + id).with(as(co))));
        assertThat(loan.get("class").asText()).isEqualTo("SUBSTANDARD");
        BigDecimal suspended = new BigDecimal(loan.get("suspended").asText());
        assertThat(suspended).isGreaterThan(new BigDecimal("30000"));   // three instalments' interest, none of it income
        reconciles("1400", "1410", "1490", "2460");

        cashIn(acct, "2000000");
        ok(postAs(ops, "/api/business-date/move", Map.of("to", due.plusDays(94).toString())));
        loan = ok(mvc.perform(get("/api/loans/" + id).with(as(co))));
        assertThat(new BigDecimal(loan.get("suspended").asText())).isEqualByComparingTo("0");   // paid, so earned
        reconciles("1400", "1410", "1490", "2460");

        JsonNode then = ok(mvc.perform(get("/api/returns/loan-classification").param("date", performingDay.toString()).with(as(finance))));
        assertThat(then.get("note").asText()).contains("close of business on " + performingDay);
        boolean normalThen = false;
        for (JsonNode k : then.get("by_class")) {
            if (k.get("code").asText().equals("NORMAL") && k.get("loans").asInt() > 0) {
                normalThen = true;
            }
        }
        assertThat(normalThen).isTrue();
        JsonNode deposits = ok(mvc.perform(get("/api/returns/deposits").param("date", performingDay.toString()).with(as(finance))));
        assertThat(deposits.get("as_of").asText()).isEqualTo(performingDay.toString());
    }
}
