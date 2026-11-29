package rw.corebanking.calendar;

import java.time.Clock;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import rw.corebanking.audit.AuditService;
import rw.corebanking.common.ApiException;

/**
 * Two dates. The <b>processing date</b> (business date) is the bank's working day: transactions are booked on it,
 * and close of business moves it to the next working day of the bank's calendar. The <b>system date</b> is the real
 * date, from the clock, and is never changed: every record also keeps when it really happened.
 *
 * <p>Close of business may run ahead of the system date (before a long weekend), at most the calendar's
 * "days ahead", and only with an authoriser. A closed day is never reopened: going back is done with value dates.
 */
@Service
public class BusinessDateService {

    private final NamedParameterJdbcTemplate jdbc;
    private final Clock clock;
    private final AuditService audit;
    private final CalendarSettings calendar;
    private final ObjectProvider<EndOfDayJob> jobs;

    public BusinessDateService(NamedParameterJdbcTemplate jdbc, Clock clock, AuditService audit, CalendarSettings calendar,
                               ObjectProvider<EndOfDayJob> jobs) {
        this.jdbc = jdbc;
        this.clock = clock;
        this.audit = audit;
        this.calendar = calendar;
        this.jobs = jobs;
    }

    public record Day(LocalDate date, String status) {}

    /** The processing date; the very first one is the system date. */
    @Transactional
    public Day current() {
        List<Day> open = jdbc.query("SELECT business_date, status FROM business_dates WHERE status <> 'CLOSED'", Map.of(),
                (rs, i) -> new Day(rs.getObject("business_date", LocalDate.class), rs.getString("status")));
        if (!open.isEmpty()) {
            return open.get(0);
        }
        Integer any = jdbc.queryForObject("SELECT count(*) FROM business_dates", Map.of(), Integer.class);
        if (any != null && any > 0) {
            throw ApiException.conflict("no_open_day");
        }
        LocalDate today = systemDate();
        jdbc.update("INSERT INTO business_dates (business_date, status) VALUES (:d, 'OPEN') ON CONFLICT DO NOTHING", Map.of("d", today));
        return new Day(today, "OPEN");
    }

    /** The real date, in the bank's time zone. */
    public LocalDate systemDate() {
        return LocalDate.now(clock);
    }

    /**
     * The open day, locked against closing until the caller's transaction ends: postings use it, so a day cannot
     * close while money is being booked on it.
     */
    public LocalDate openForPosting() {
        current();
        List<LocalDate> open = jdbc.query("SELECT business_date FROM business_dates WHERE status = 'OPEN' FOR SHARE", Map.of(),
                (rs, i) -> rs.getObject("business_date", LocalDate.class));
        if (open.isEmpty()) {
            throw ApiException.conflict("end_of_day_running");
        }
        return open.get(0);
    }

    /** Where close of business would take the processing date, and whether that needs an authoriser. */
    public record Plan(LocalDate processing, LocalDate next, LocalDate system, boolean ahead, boolean tooFarAhead) {}

    public Plan plan() {
        LocalDate processing = current().date();
        LocalDate next = calendar.nextWorkingDay(processing);
        LocalDate system = systemDate();
        int maxAhead = calendar.settings().maxDaysAhead();
        return new Plan(processing, next, system, next.isAfter(system), next.isAfter(system.plusDays(maxAhead)));
    }

    /**
     * Closes the processing date: runs the end-of-day jobs, then opens the next working day.
     *
     * @param expected  the date the caller means to close (null: whatever is open); refused if it moved meanwhile
     * @param ahead     the next day may be after the system date (an authoriser agreed, or test mode)
     * @param anyDistance  ignore the calendar's "days ahead" limit (test mode only)
     */
    @Transactional
    public Day close(String by, LocalDate expected, boolean ahead, boolean anyDistance) {
        Day day = current();
        if (expected != null && !expected.equals(day.date())) {
            throw ApiException.conflict("processing_date_moved");
        }
        List<LocalDate> locked = jdbc.query("SELECT business_date FROM business_dates WHERE business_date = :d AND status = 'OPEN' FOR UPDATE",
                Map.of("d", day.date()), (rs, i) -> rs.getObject("business_date", LocalDate.class));
        if (locked.isEmpty()) {
            throw ApiException.conflict("end_of_day_running");
        }
        LocalDate next = calendar.nextWorkingDay(day.date());
        LocalDate system = systemDate();
        if (next.isAfter(system) && !ahead) {
            throw ApiException.conflict("authoriser_needed");
        }
        if (next.isAfter(system.plusDays(calendar.settings().maxDaysAhead())) && !anyDistance) {
            throw ApiException.conflict("too_far_ahead");
        }
        jdbc.update("UPDATE business_dates SET status = 'CLOSING' WHERE business_date = :d", Map.of("d", day.date()));
        List<String> log = new ArrayList<>();
        jobs.orderedStream().sorted(Comparator.comparingInt(EndOfDayJob::order)).forEach(job -> {
            String result = job.run(day.date(), next);
            log.add(job.name() + ": " + (result == null ? "done" : result));
        });
        jdbc.update("UPDATE business_dates SET status = 'CLOSED', closed_at = now(), closed_by = :by WHERE business_date = :d",
                new MapSqlParameterSource().addValue("d", day.date()).addValue("by", by));
        jdbc.update("INSERT INTO business_dates (business_date, status) VALUES (:d, 'OPEN')", Map.of("d", next));
        Map<String, Object> details = new LinkedHashMap<>();
        details.put("next", next.toString());
        details.put("system_date", system.toString());
        details.put("jobs", log);
        audit.record("business_date.closed", "business_date", day.date(), details);
        return new Day(next, "OPEN");
    }
}
