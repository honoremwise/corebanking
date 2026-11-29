package rw.corebanking.calendar;

import java.time.DayOfWeek;
import java.time.LocalDate;
import java.time.format.TextStyle;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import rw.corebanking.approval.ApprovalService;
import rw.corebanking.common.ApiException;
import rw.corebanking.security.StaffPrincipal;

/** Asking for calendar changes. Each waits for a second person in operations (see CalendarApprovals). */
@Service
public class CalendarRequests {

    public static final String SETTINGS_KIND = "CALENDAR_SETTINGS";
    public static final String DAY_KIND = "CALENDAR_DAY";

    private final CalendarSettings calendar;
    private final BusinessDateService days;
    private final ApprovalService approvals;

    public CalendarRequests(CalendarSettings calendar, BusinessDateService days, ApprovalService approvals) {
        this.calendar = calendar;
        this.days = days;
        this.approvals = approvals;
    }

    @Transactional
    public UUID settings(List<Integer> workingDays, int maxDaysAhead, int backValueDays, StaffPrincipal maker) {
        if (workingDays == null || workingDays.isEmpty() || workingDays.stream().anyMatch(d -> d == null || d < 1 || d > 7)) {
            throw ApiException.invalid("invalid_working_days", "working_days");
        }
        List<Integer> week = workingDays.stream().distinct().sorted().toList();
        if (maxDaysAhead < 0 || maxDaysAhead > 10) {
            throw ApiException.invalid("invalid_days_ahead", "max_days_ahead");
        }
        if (backValueDays < 0 || backValueDays > 365) {
            throw ApiException.invalid("invalid_back_value_days", "back_value_days");
        }
        CalendarSettings.Settings now = calendar.settings();
        if (now.workingDays().equals(week) && now.maxDaysAhead() == maxDaysAhead && now.backValueDays() == backValueDays) {
            throw ApiException.invalid("nothing_changed", null);
        }
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("working_days", week);
        payload.put("max_days_ahead", maxDaysAhead);
        payload.put("back_value_days", backValueDays);
        payload.put("before", now);
        String summary = "Calendar: working days " + names(week) + "; close of business up to " + maxDaysAhead
                + " days ahead; value dates up to " + backValueDays + " days back";
        return approvals.create(SETTINGS_KIND, summary, payload, maker);
    }

    /** A public holiday (closed) or a special working day (open), after the processing date. */
    @Transactional
    public UUID addDay(LocalDate date, String kind, String name, StaffPrincipal maker) {
        future(date);
        String k = kind == null ? "" : kind.trim().toUpperCase(Locale.ROOT);
        if (!k.equals("HOLIDAY") && !k.equals("WORKING")) {
            throw ApiException.invalid("invalid", "kind");
        }
        String n = name == null ? "" : name.trim();
        if (n.isEmpty() || n.length() > 120) {
            throw ApiException.invalid("required", "name");
        }
        if (calendar.days(date).stream().anyMatch(d -> d.date().equals(date))) {
            throw ApiException.conflict("day_already_set");
        }
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("action", "add");
        payload.put("date", date.toString());
        payload.put("kind", k);
        payload.put("name", n);
        return approvals.create(DAY_KIND, (k.equals("HOLIDAY") ? "Holiday " : "Special working day ") + date + ": " + n, payload, maker);
    }

    @Transactional
    public UUID removeDay(LocalDate date, StaffPrincipal maker) {
        future(date);
        CalendarSettings.SpecialDay day = calendar.days(date).stream().filter(d -> d.date().equals(date)).findFirst()
                .orElseThrow(ApiException::notFound);
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("action", "remove");
        payload.put("date", date.toString());
        return approvals.create(DAY_KIND, "Remove " + (day.kind().equals("HOLIDAY") ? "holiday " : "special working day ")
                + date + ": " + day.name(), payload, maker);
    }

    /** Days up to the processing date are history: only later ones can change. */
    private void future(LocalDate date) {
        if (date == null) {
            throw ApiException.invalid("required", "date");
        }
        if (!date.isAfter(days.current().date())) {
            throw ApiException.invalid("date_not_after_processing_date", "date");
        }
    }

    static String names(List<Integer> week) {
        return String.join(", ", week.stream().map(d -> DayOfWeek.of(d).getDisplayName(TextStyle.SHORT, Locale.ENGLISH)).toList());
    }
}
