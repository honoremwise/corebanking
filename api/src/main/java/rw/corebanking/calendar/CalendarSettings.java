package rw.corebanking.calendar;

import com.fasterxml.jackson.databind.JsonNode;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import rw.corebanking.audit.AuditService;
import rw.corebanking.common.ApiException;

/**
 * The bank's calendar, as it stands: the working week, holidays and special working days, how far close of business
 * may run ahead of the system date, and how far back entries may be value-dated. Applying a change happens here once
 * it is authorised (CalendarRequests asks for it).
 */
@Service
public class CalendarSettings {

    private final NamedParameterJdbcTemplate jdbc;
    private final AuditService audit;

    public CalendarSettings(NamedParameterJdbcTemplate jdbc, AuditService audit) {
        this.jdbc = jdbc;
        this.audit = audit;
    }

    /** {@code workingDays}: ISO weekdays, 1 Monday to 7 Sunday. */
    public record Settings(List<Integer> workingDays, int maxDaysAhead, int backValueDays) {}

    public record SpecialDay(LocalDate date, String kind, String name) {}

    public Settings settings() {
        return jdbc.queryForObject("SELECT working_days, max_days_ahead, back_value_days FROM bank_calendar", Map.of(),
                (rs, i) -> new Settings(Arrays.stream(rs.getString(1).split(",")).map(Integer::valueOf).toList(),
                        rs.getInt(2), rs.getInt(3)));
    }

    public List<SpecialDay> days(LocalDate from) {
        return jdbc.query("SELECT day, kind, name FROM calendar_days WHERE day >= :from ORDER BY day", Map.of("from", from),
                (rs, i) -> new SpecialDay(rs.getObject(1, LocalDate.class), rs.getString(2), rs.getString(3)));
    }

    /**
     * The first working day after {@code day}: a special working day always is; a holiday never is; otherwise the
     * working week decides.
     */
    public LocalDate nextWorkingDay(LocalDate day) {
        Settings s = settings();
        Map<LocalDate, String> special = new LinkedHashMap<>();
        jdbc.query("SELECT day, kind FROM calendar_days WHERE day > :from AND day <= :to",
                new MapSqlParameterSource().addValue("from", day).addValue("to", day.plusDays(400)),
                rs -> { special.put(rs.getObject(1, LocalDate.class), rs.getString(2)); });
        for (LocalDate d = day.plusDays(1); !d.isAfter(day.plusDays(400)); d = d.plusDays(1)) {
            if (working(d, s, special)) {
                return d;
            }
        }
        throw ApiException.conflict("no_working_day");
    }

    static boolean working(LocalDate d, Settings s, Map<LocalDate, String> special) {
        String kind = special.get(d);
        if ("WORKING".equals(kind)) {
            return true;
        }
        if ("HOLIDAY".equals(kind)) {
            return false;
        }
        return s.workingDays().contains(d.getDayOfWeek().getValue());
    }

    @Transactional
    public void applySettings(JsonNode p) {
        List<Integer> days = new ArrayList<>();
        p.get("working_days").forEach(n -> days.add(n.asInt()));
        Settings before = settings();
        jdbc.update("""
                UPDATE bank_calendar SET working_days = :days, max_days_ahead = :ahead, back_value_days = :back, updated_at = now()
                """, new MapSqlParameterSource().addValue("days", String.join(",", days.stream().sorted().map(String::valueOf).toList()))
                .addValue("ahead", p.get("max_days_ahead").asInt()).addValue("back", p.get("back_value_days").asInt()));
        Map<String, Object> details = new LinkedHashMap<>();
        details.put("before", before);
        details.put("after", settings());
        audit.record("calendar.settings_changed", "calendar", "settings", details);
    }

    @Transactional
    public void applyDay(JsonNode p) {
        LocalDate day = LocalDate.parse(p.get("date").asText());
        if ("remove".equals(p.get("action").asText())) {
            jdbc.update("DELETE FROM calendar_days WHERE day = :d", Map.of("d", day));
            audit.record("calendar.day_removed", "calendar", day, Map.of());
        } else {
            jdbc.update("INSERT INTO calendar_days (day, kind, name) VALUES (:d, :kind, :name)", new MapSqlParameterSource()
                    .addValue("d", day).addValue("kind", p.get("kind").asText()).addValue("name", p.get("name").asText()));
            audit.record("calendar.day_added", "calendar", day, Map.of("kind", p.get("kind").asText(), "name", p.get("name").asText()));
        }
    }
}
