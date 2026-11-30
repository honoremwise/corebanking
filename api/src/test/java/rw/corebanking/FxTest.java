package rw.corebanking;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;

import com.fasterxml.jackson.databind.JsonNode;
import java.math.BigDecimal;
import java.time.Duration;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import rw.corebanking.calendar.BusinessDateService;
import rw.corebanking.security.Role;
import rw.corebanking.staff.Staff;

/** Foreign currencies: approved rates, USD accounts, exchange at buy and sell rates with the margin to income, revaluation. */
class FxTest extends AccountTestSupport {

    @Autowired
    BusinessDateService days;

    @AfterEach
    void standardCalendar() {
        jdbc.update("UPDATE bank_calendar SET working_days = '1,2,3,4,5', max_days_ahead = 4, back_value_days = 30", Map.of());
    }

    BigDecimal gl(String code) {
        return jdbc.queryForObject("""
                SELECT coalesce(sum(l.debit - l.credit), 0) FROM journal_lines l JOIN gl_accounts g ON g.id = l.gl_account_id WHERE g.code = :c
                """, Map.of("c", code), BigDecimal.class);
    }

    void rates(LocalDate from, String buy, String mid, String sell) throws Exception {
        approve(finance2, ok(postAs(finance, "/api/exchange-rates", Map.of("effective_on", from.toString(),
                "rates", List.of(Map.of("currency", "USD", "buy", buy, "mid", mid, "sell", sell))))));
    }

    @Test
    void customersExchangeAtTheBanksRatesAndPositionsAreRevalued() throws Exception {
        jdbc.update("UPDATE bank_calendar SET working_days = '1,2,3,4,5,6,7', max_days_ahead = 4", Map.of());
        Staff ops = newStaff(Role.OPERATIONS);
        LocalDate p = days.current().date();
        LocalDate s = days.systemDate();
        if (p.isAfter(s)) {
            clock.advance(Duration.ofDays(ChronoUnit.DAYS.between(s, p)));
        }
        postAs(finance, "/api/exchange-rates", Map.of("rates", List.of(Map.of("currency", "USD", "buy", "1340", "mid", "1320", "sell", "1300"))))
                .andExpect(jsonPath("$.code").value("buy_mid_sell_order"));
        rates(p, "1300", "1320", "1340");
        products();
        postAs(finance, "/api/products", Map.of("code", "USD-X-" + suffix, "name", "Wrong", "line", "CURRENT", "currency", "USD", "balance_gl_code", "2010"))
                .andExpect(jsonPath("$.code").value("gl_currency_mismatch"));
        approve(finance2, ok(postAs(finance, "/api/products", Map.of("code", "USD-" + suffix, "name", "Dollar current", "line", "CURRENT",
                "currency", "USD", "balance_gl_code", "2010-USD"))));

        String c = customer();
        String rwf = open(c, "CUR-" + suffix, Map.of());
        String usd = open(c, "USD-" + suffix, Map.of());
        cashIn(rwf, "2000000");
        postAs(officer, "/api/transfers", Map.of("from_account_id", rwf, "to_account_id", usd, "amount", "1000"))
                .andExpect(jsonPath("$.code").value("use_currency_exchange"));

        JsonNode q = ok(mvc.perform(get("/api/fx/quote").param("from", rwf).param("to", usd).param("amount", "1340000").with(as(officer))));
        assertThat(q.get("credited").asText()).isEqualTo("1000.00");
        BigDecimal income = gl("4200");
        ok(postAs(officer, "/api/fx/exchange", Map.of("from_account_id", rwf, "to_account_id", usd, "amount", "1340000")));   // the bank sells at 1,340
        assertThat(balance(rwf)).isEqualTo("660000.00");
        assertThat(balance(usd)).isEqualTo("1000.00");
        assertThat(gl("4200").subtract(income)).isEqualByComparingTo("-20000");   // 1,340,000 - 1,000 x 1,320 earned

        ok(postAs(officer, "/api/fx/exchange", Map.of("from_account_id", usd, "to_account_id", rwf, "amount", "500")));   // the bank buys at 1,300
        assertThat(balance(usd)).isEqualTo("500.00");
        assertThat(balance(rwf)).isEqualTo("1310000.00");
        assertThat(gl("4200").subtract(income)).isEqualByComparingTo("-30000");
        assertThat(gl("1950-USD")).isEqualByComparingTo("500");          // the bank owes the customer 500 USD it does not hold
        assertThat(gl("1951-USD")).isEqualByComparingTo("-660000");

        rates(p.plusDays(1), "1310", "1330", "1350");
        BigDecimal reval = gl("4300");
        ok(postAs(ops, "/api/business-date/move", Map.of("to", p.plusDays(2).toString())));
        assertThat(gl("1951-USD")).isEqualByComparingTo("-665000");     // 500 x 1,330
        assertThat(gl("4300").subtract(reval)).isEqualByComparingTo("5000");   // a loss: the dollar rose while the bank was short
    }
}
