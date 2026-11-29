package rw.corebanking;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.fasterxml.jackson.databind.JsonNode;
import java.time.Duration;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.test.web.servlet.ResultActions;
import rw.corebanking.calendar.BusinessDateService;
import rw.corebanking.calendar.CalendarSettings;
import rw.corebanking.security.Role;
import rw.corebanking.staff.Staff;

class CalendarTest extends BaseTest {

    @Autowired
    NamedParameterJdbcTemplate jdbc;
    @Autowired
    CalendarSettings calendar;
    @Autowired
    BusinessDateService days;

    private void week(String days, int ahead) {
        jdbc.update("UPDATE bank_calendar SET working_days = :d, max_days_ahead = :a, back_value_days = 30",
                new MapSqlParameterSource().addValue("d", days).addValue("a", ahead));
    }

    @BeforeEach
    @AfterEach
    void standardCalendar() {
        week("1,2,3,4,5", 4);
        jdbc.update("DELETE FROM calendar_days", Map.of());
    }

    private ResultActions postAs(Staff s, String url, Object body) throws Exception {
        return mvc.perform(post(url).with(as(s)).with(csrf()).contentType(MediaType.APPLICATION_JSON).content(write(body)));
    }

    /** Processing date and system date made equal, every day a working day. */
    private LocalDate aligned(Staff ops) throws Exception {
        week("1,2,3,4,5,6,7", 4);
        LocalDate processing = days.current().date();
        LocalDate system = days.systemDate();
        if (processing.isAfter(system)) {
            clock.advance(Duration.ofDays(ChronoUnit.DAYS.between(system, processing)));
        } else if (processing.isBefore(system)) {
            postAs(ops, "/api/business-date/move", Map.of("to", system.toString())).andExpect(status().isOk());
        }
        assertThat(days.current().date()).isEqualTo(days.systemDate());
        return days.systemDate();
    }

    @Test
    void theNextWorkingDayFollowsTheWeekHolidaysAndSpecialDays() {
        LocalDate friday = LocalDate.of(2031, 1, 3);
        assertThat(calendar.nextWorkingDay(friday)).isEqualTo(LocalDate.of(2031, 1, 6));  // Monday
        jdbc.update("INSERT INTO calendar_days (day, kind, name) VALUES ('2031-01-06', 'HOLIDAY', 'Test holiday')", Map.of());
        assertThat(calendar.nextWorkingDay(friday)).isEqualTo(LocalDate.of(2031, 1, 7));  // Tuesday
        jdbc.update("INSERT INTO calendar_days (day, kind, name) VALUES ('2031-01-04', 'WORKING', 'Open Saturday')", Map.of());
        assertThat(calendar.nextWorkingDay(friday)).isEqualTo(LocalDate.of(2031, 1, 4));
        week("1,2,3,4,5,6,7", 4);
        assertThat(calendar.nextWorkingDay(LocalDate.of(2031, 1, 5))).isEqualTo(LocalDate.of(2031, 1, 7));  // Monday is still a holiday
    }

    @Test
    void closingAheadOfTheSystemDateNeedsASecondOperationsOfficerAndHasALimit() throws Exception {
        Staff ops = newStaff(Role.OPERATIONS);
        Staff other = newStaff(Role.OPERATIONS);
        LocalDate today = aligned(ops);

        JsonNode asked = body(mvc.perform(post("/api/business-date/close").with(as(ops)).with(csrf()))
                .andExpect(status().isAccepted()).andExpect(jsonPath("$.next").value(today.plusDays(1).toString())).andReturn());
        assertThat(days.current().date()).isEqualTo(today);  // nothing moved yet
        postAs(ops, "/api/approvals/" + asked.get("approval_id").asText() + "/approve", Map.of())
                .andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("own_request"));
        postAs(other, "/api/approvals/" + asked.get("approval_id").asText() + "/approve", Map.of())
                .andExpect(status().isOk()).andExpect(jsonPath("$.result_ref").value(today.plusDays(1).toString()));
        assertThat(days.current().date()).isEqualTo(today.plusDays(1));

        week("1,2,3,4,5,6,7", 1);  // at most one day ahead
        mvc.perform(post("/api/business-date/close").with(as(ops)).with(csrf()))
                .andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("too_far_ahead"));

        clock.advance(Duration.ofDays(1));  // the real date catches up: closing is ordinary again
        mvc.perform(post("/api/business-date/close").with(as(ops)).with(csrf())).andExpect(status().isAccepted());
        clock.advance(Duration.ofDays(1));
        String closed = body(mvc.perform(get("/api/audit").param("entity", "business_date").with(as(newStaff(Role.AUDITOR))))
                .andReturn()).get("items").get(0).get("action").asText();
        assertThat(closed).isEqualTo("business_date.closed");
    }

    @Test
    void calendarChangesWaitForASecondOperationsOfficer() throws Exception {
        Staff ops = newStaff(Role.OPERATIONS);
        Staff other = newStaff(Role.OPERATIONS);
        LocalDate processing = days.current().date();
        postAs(ops, "/api/calendar/days", Map.of("date", processing.toString(), "kind", "HOLIDAY", "name", "Too late"))
                .andExpect(jsonPath("$.code").value("date_not_after_processing_date"));
        LocalDate later = processing.plusDays(20);
        JsonNode asked = body(postAs(ops, "/api/calendar/days", Map.of("date", later.toString(), "kind", "HOLIDAY", "name", "Company day"))
                .andExpect(status().isCreated()).andReturn());
        assertThat(calendar.days(processing)).isEmpty();
        postAs(other, "/api/approvals/" + asked.get("approval_id").asText() + "/approve", Map.of()).andExpect(status().isOk());
        mvc.perform(get("/api/calendar").with(as(ops))).andExpect(jsonPath("$.days[0].name").value("Company day"))
                .andExpect(jsonPath("$.test_mode").value(true));

        JsonNode week = body(postAs(ops, "/api/calendar/settings", Map.of("working_days", List.of(6, 1, 2, 3, 4, 5),
                "max_days_ahead", 3, "back_value_days", 10)).andExpect(status().isCreated()).andReturn());
        assertThat(calendar.settings().workingDays()).containsExactly(1, 2, 3, 4, 5);
        postAs(other, "/api/approvals/" + week.get("approval_id").asText() + "/approve", Map.of()).andExpect(status().isOk());
        assertThat(calendar.settings()).isEqualTo(new CalendarSettings.Settings(List.of(1, 2, 3, 4, 5, 6), 3, 10));
        postAs(ops, "/api/calendar/settings", Map.of("working_days", List.of(), "max_days_ahead", 3, "back_value_days", 10))
                .andExpect(jsonPath("$.code").value("invalid_working_days"));

        JsonNode removal = body(postAs(ops, "/api/calendar/days/" + later + "/remove", Map.of()).andExpect(status().isCreated()).andReturn());
        postAs(other, "/api/approvals/" + removal.get("approval_id").asText() + "/approve", Map.of()).andExpect(status().isOk());
        assertThat(calendar.days(processing)).isEmpty();
    }

    @Test
    void testModeMovesTheProcessingDateForwardOnly() throws Exception {
        Staff ops = newStaff(Role.OPERATIONS);
        LocalDate start = aligned(ops);
        postAs(ops, "/api/business-date/move", Map.of("to", start.plusDays(10).toString()))
                .andExpect(status().isOk()).andExpect(jsonPath("$.date").value(start.plusDays(10).toString()));
        postAs(ops, "/api/business-date/move", Map.of("to", start.toString()))
                .andExpect(jsonPath("$.code").value("only_forward"));
        Integer closes = jdbc.queryForObject("SELECT count(*) FROM business_dates WHERE business_date >= :s AND status = 'CLOSED'",
                Map.of("s", start), Integer.class);
        assertThat(closes).isEqualTo(10);
        mvc.perform(get("/api/me").with(as(ops))).andExpect(jsonPath("$.test_mode").value(true))
                .andExpect(jsonPath("$.system_time").exists());
        clock.advance(Duration.ofDays(10));  // leave the dates aligned for other tests
    }
}
