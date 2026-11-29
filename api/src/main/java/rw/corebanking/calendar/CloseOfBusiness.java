package rw.corebanking.calendar;

import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import rw.corebanking.approval.ApprovalService;
import rw.corebanking.audit.AuditService;
import rw.corebanking.common.ApiException;
import rw.corebanking.config.CoreProperties;
import rw.corebanking.security.StaffPrincipal;

/**
 * Running close of business from the screens. Up to the system date it runs at once; ahead of it, it waits for a
 * second person in operations. In test mode, the processing date can be moved forward any distance in one go.
 */
@Service
public class CloseOfBusiness {

    public static final String AHEAD_KIND = "BUSINESS_DATE_AHEAD";
    static final int MOST_DAYS_AT_ONCE = 400;

    private final BusinessDateService days;
    private final ApprovalService approvals;
    private final AuditService audit;
    private final CoreProperties props;

    public CloseOfBusiness(BusinessDateService days, ApprovalService approvals, AuditService audit, CoreProperties props) {
        this.days = days;
        this.approvals = approvals;
        this.audit = audit;
        this.props = props;
    }

    /** Either the new processing date, or the request waiting for an authoriser. */
    public record Result(BusinessDateService.Day day, UUID approvalId, LocalDate next) {}

    @Transactional
    public Result close(StaffPrincipal by) {
        BusinessDateService.Plan plan = days.plan();
        if (!plan.ahead()) {
            return new Result(days.close(by.username(), plan.processing(), false, false), null, plan.next());
        }
        if (plan.tooFarAhead()) {
            throw ApiException.conflict("too_far_ahead");
        }
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("from", plan.processing().toString());
        payload.put("to", plan.next().toString());
        payload.put("system_date", plan.system().toString());
        UUID id = approvals.create(AHEAD_KIND, "Close business day " + plan.processing() + " and open " + plan.next()
                + ", ahead of the system date " + plan.system(), payload, by);
        return new Result(null, id, plan.next());
    }

    /** Test mode only: close day after day until the processing date reaches {@code to}. */
    @Transactional
    public BusinessDateService.Day moveTo(LocalDate to, StaffPrincipal by) {
        if (!props.testMode()) {
            throw ApiException.conflict("test_mode_off");
        }
        BusinessDateService.Day day = days.current();
        if (!to.isAfter(day.date())) {
            throw ApiException.invalid("only_forward", "to");
        }
        LocalDate from = day.date();
        int n = 0;
        while (day.date().isBefore(to)) {
            if (++n > MOST_DAYS_AT_ONCE) {
                throw ApiException.invalid("too_many_days", "to");
            }
            day = days.close(by.username(), day.date(), true, true);  // the audit log notes test mode
        }
        audit.record("business_date.moved_in_test_mode", "business_date", from, Map.of("to", day.date().toString(), "days_closed", n));
        return day;
    }
}
