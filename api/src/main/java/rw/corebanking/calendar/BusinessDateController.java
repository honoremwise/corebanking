package rw.corebanking.calendar;

import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;
import rw.corebanking.config.CoreProperties;
import rw.corebanking.security.CurrentStaff;

/** The processing date, close of business, and the bank's calendar. */
@RestController
public class BusinessDateController {

    private final BusinessDateService days;
    private final CloseOfBusiness cob;
    private final CalendarSettings calendar;
    private final CalendarRequests requests;
    private final CoreProperties props;

    public BusinessDateController(BusinessDateService days, CloseOfBusiness cob, CalendarSettings calendar,
                                  CalendarRequests requests, CoreProperties props) {
        this.days = days;
        this.cob = cob;
        this.calendar = calendar;
        this.requests = requests;
        this.props = props;
    }

    @GetMapping("/api/business-date")
    public BusinessDateService.Day current() {
        return days.current();
    }

    /** Everything the close-of-business screen shows. */
    @GetMapping("/api/calendar")
    @PreAuthorize("hasAuthority('calendar.view')")
    public Map<String, Object> calendar() {
        BusinessDateService.Plan plan = days.plan();
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("processing_date", plan.processing());
        out.put("system_date", plan.system());
        out.put("next_working_day", plan.next());
        out.put("next_needs_authoriser", plan.ahead());
        out.put("next_too_far_ahead", plan.tooFarAhead());
        out.put("settings", calendar.settings());
        out.put("days", calendar.days(plan.processing().minusDays(31)));
        out.put("test_mode", props.testMode());
        return out;
    }

    /** Close of business: at once up to the system date; ahead of it, a request for another operations officer. */
    @PostMapping("/api/business-date/close")
    @PreAuthorize("hasAuthority('cob.run')")
    public ResponseEntity<Map<String, Object>> close() {
        CloseOfBusiness.Result r = cob.close(CurrentStaff.get());
        Map<String, Object> out = new LinkedHashMap<>();
        if (r.day() != null) {
            out.put("date", r.day().date());
            out.put("status", r.day().status());
            return ResponseEntity.ok(out);
        }
        out.put("approval_id", r.approvalId());
        out.put("next", r.next());
        return ResponseEntity.status(HttpStatus.ACCEPTED).body(out);
    }

    public record MoveIn(LocalDate to) {}

    /** Test mode only: close of business day after day, up to a date. */
    @PostMapping("/api/business-date/move")
    @PreAuthorize("hasAuthority('cob.test_mode')")
    public BusinessDateService.Day move(@RequestBody MoveIn data) {
        if (data.to() == null) {
            throw rw.corebanking.common.ApiException.invalid("required", "to");
        }
        return cob.moveTo(data.to(), CurrentStaff.get());
    }

    public record SettingsIn(List<Integer> workingDays, Integer maxDaysAhead, Integer backValueDays) {}

    @PostMapping("/api/calendar/settings")
    @PreAuthorize("hasAuthority('calendar.settings')")
    @org.springframework.web.bind.annotation.ResponseStatus(HttpStatus.CREATED)
    public Map<String, Object> settings(@RequestBody SettingsIn data) {
        return Map.of("approval_id", requests.settings(data.workingDays(), data.maxDaysAhead() == null ? -1 : data.maxDaysAhead(),
                data.backValueDays() == null ? -1 : data.backValueDays(), CurrentStaff.get()));
    }

    public record DayIn(LocalDate date, String kind, String name) {}

    @PostMapping("/api/calendar/days")
    @PreAuthorize("hasAuthority('calendar.days')")
    @org.springframework.web.bind.annotation.ResponseStatus(HttpStatus.CREATED)
    public Map<String, Object> addDay(@RequestBody DayIn data) {
        return Map.of("approval_id", requests.addDay(data.date(), data.kind(), data.name(), CurrentStaff.get()));
    }

    @PostMapping("/api/calendar/days/{date}/remove")
    @PreAuthorize("hasAuthority('calendar.days')")
    @org.springframework.web.bind.annotation.ResponseStatus(HttpStatus.CREATED)
    public Map<String, Object> removeDay(@PathVariable LocalDate date) {
        return Map.of("approval_id", requests.removeDay(date, CurrentStaff.get()));
    }
}
