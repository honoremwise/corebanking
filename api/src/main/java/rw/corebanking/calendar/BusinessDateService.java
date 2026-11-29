package rw.corebanking.calendar;

import java.time.Clock;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import rw.corebanking.audit.AuditService;
import rw.corebanking.common.ApiException;

/**
 * The bank's business date: transactions are booked on it, whatever the clock says. Closing a day (end of day)
 * opens the next one; later phases add interest, fees and loan jobs to the close. A day after today's real date is
 * never opened.
 */
@Service
public class BusinessDateService {

    private final NamedParameterJdbcTemplate jdbc;
    private final Clock clock;
    private final AuditService audit;

    public BusinessDateService(NamedParameterJdbcTemplate jdbc, Clock clock, AuditService audit) {
        this.jdbc = jdbc;
        this.clock = clock;
        this.audit = audit;
    }

    public record Day(LocalDate date, String status) {}

    /** The day being worked on; the first day is today's date. */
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
        LocalDate today = LocalDate.now(clock);
        jdbc.update("INSERT INTO business_dates (business_date, status) VALUES (:d, 'OPEN') ON CONFLICT DO NOTHING", Map.of("d", today));
        return new Day(today, "OPEN");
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

    @Transactional
    public Day close(String by) {
        Day day = current();
        List<LocalDate> locked = jdbc.query("SELECT business_date FROM business_dates WHERE business_date = :d AND status = 'OPEN' FOR UPDATE",
                Map.of("d", day.date()), (rs, i) -> rs.getObject("business_date", LocalDate.class));
        if (locked.isEmpty()) {
            throw ApiException.conflict("end_of_day_running");
        }
        LocalDate next = day.date().plusDays(1);
        if (next.isAfter(LocalDate.now(clock))) {
            throw ApiException.conflict("next_day_not_reached");
        }
        jdbc.update("UPDATE business_dates SET status = 'CLOSED', closed_at = now(), closed_by = :by WHERE business_date = :d",
                new MapSqlParameterSource().addValue("d", day.date()).addValue("by", by));
        jdbc.update("INSERT INTO business_dates (business_date, status) VALUES (:d, 'OPEN')", Map.of("d", next));
        audit.record("business_date.closed", "business_date", day.date(), Map.of("next", next.toString()));
        return new Day(next, "OPEN");
    }
}
