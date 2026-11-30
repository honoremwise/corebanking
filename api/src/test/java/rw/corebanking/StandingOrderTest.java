package rw.corebanking;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;

import com.fasterxml.jackson.databind.JsonNode;
import java.time.Duration;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import rw.corebanking.calendar.BusinessDateService;
import rw.corebanking.security.Role;
import rw.corebanking.staff.Staff;
import rw.corebanking.standing.StandingOrderService;

/** Standing orders: approval, payment at close of business, retries when funds are short, cancellation. */
class StandingOrderTest extends AccountTestSupport {

    @Autowired
    BusinessDateService days;

    @AfterEach
    void standardCalendar() {
        jdbc.update("UPDATE bank_calendar SET working_days = '1,2,3,4,5', max_days_ahead = 4, back_value_days = 30", Map.of());
    }

    @Test
    void nextDatesKeepTheDayOfTheMonth() {
        LocalDate start = LocalDate.of(2026, 1, 31);
        LocalDate feb = StandingOrderService.next(start, start, "MONTHLY");
        assertThat(feb).isEqualTo(LocalDate.of(2026, 2, 28));
        assertThat(StandingOrderService.next(start, feb, "MONTHLY")).isEqualTo(LocalDate.of(2026, 3, 31));
        assertThat(StandingOrderService.next(start, start, "WEEKLY")).isEqualTo(LocalDate.of(2026, 2, 7));
        assertThat(StandingOrderService.next(start, start, "QUARTERLY")).isEqualTo(LocalDate.of(2026, 4, 30));
    }

    JsonNode order(String id, String account) throws Exception {
        for (JsonNode o : ok(mvc.perform(get("/api/standing-orders").param("account", account).with(as(officer))))) {
            if (o.get("id").asText().equals(id)) {
                return o;
            }
        }
        throw new AssertionError("order not listed");
    }

    @Test
    void ordersArePaidAtCloseOfBusinessAndRetriedWhenFundsAreShort() throws Exception {
        jdbc.update("UPDATE bank_calendar SET working_days = '1,2,3,4,5,6,7', max_days_ahead = 4", Map.of());
        Staff ops = newStaff(Role.OPERATIONS);
        LocalDate p = days.current().date();
        LocalDate s = days.systemDate();
        if (p.isAfter(s)) {
            clock.advance(Duration.ofDays(ChronoUnit.DAYS.between(s, p)));
        }
        products();
        String c = customer();
        String current = open(c, "CUR-" + suffix, Map.of());
        String savings = open(c, "SAV-" + suffix, Map.of());
        cashIn(current, "250000");

        postAs(officer, "/api/standing-orders", Map.of("from_account_id", current, "to_account_id", savings, "amount", "100000",
                "frequency", "MONTHLY", "start_date", p.minusDays(1).toString())).andExpect(jsonPath("$.code").value("not_in_the_past"));
        JsonNode rent = ok(postAs(officer, "/api/standing-orders", Map.of("from_account_id", current, "to_account_id", savings,
                "amount", "100000", "frequency", "MONTHLY", "start_date", p.toString(), "narrative", "Savings plan")));
        JsonNode big = ok(postAs(officer, "/api/standing-orders", Map.of("from_account_id", current, "to_account_id", savings,
                "amount", "1000000", "frequency", "WEEKLY", "start_date", p.toString(), "narrative", "Too big")));
        approve(manager, rent);
        approve(manager, big);
        assertThat(order(rent.get("id").asText(), current).get("status").asText()).isEqualTo("ACTIVE");

        ok(postAs(ops, "/api/business-date/move", Map.of("to", p.plusDays(1).toString())));
        assertThat(balance(current)).isEqualTo("150000.00");
        assertThat(balance(savings)).isEqualTo("100000.00");
        JsonNode r = order(rent.get("id").asText(), current);
        assertThat(r.get("runs").asInt()).isEqualTo(1);
        assertThat(r.get("next_date").asText()).isEqualTo(p.plusMonths(1).toString());
        JsonNode b = order(big.get("id").asText(), current);
        assertThat(b.get("failed_since").asText()).isEqualTo(p.toString());
        assertThat(b.get("last_outcome").asText()).isEqualTo("insufficient_funds");

        ok(postAs(ops, "/api/business-date/move", Map.of("to", p.plusDays(4).toString())));   // retried for three days, then skipped
        b = order(big.get("id").asText(), current);
        assertThat(b.get("next_date").asText()).isEqualTo(p.plusWeeks(1).toString());
        assertThat(b.get("failed_since").isNull()).isTrue();
        List<String> outcomes = new ArrayList<>();
        ok(mvc.perform(get("/api/standing-orders/" + big.get("id").asText() + "/runs").with(as(officer)))).forEach(x -> outcomes.add(x.get("outcome").asText()));
        assertThat(outcomes).hasSize(4).containsOnly("insufficient_funds");

        ok(postAs(officer, "/api/standing-orders/" + big.get("id").asText() + "/cancel", Map.of()));
        assertThat(order(big.get("id").asText(), current).get("status").asText()).isEqualTo("CANCELLED");
        postAs(officer, "/api/standing-orders/" + big.get("id").asText() + "/cancel", Map.of()).andExpect(jsonPath("$.code").value("order_not_active"));
    }
}
