package rw.corebanking.calendar;

import com.fasterxml.jackson.databind.JsonNode;
import java.time.LocalDate;
import java.util.UUID;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import rw.corebanking.approval.ApprovalHandler;
import rw.corebanking.security.Role;
import rw.corebanking.security.StaffPrincipal;

/** Calendar changes and close of business ahead of the system date: another person in operations approves. */
@Configuration
public class CalendarApprovals {

    @Bean
    public ApprovalHandler calendarSettingsApproval(ObjectProvider<CalendarSettings> calendar) {
        return handler(CalendarRequests.SETTINGS_KIND, (p, checker) -> {
            calendar.getObject().applySettings(p);
            return "settings";
        });
    }

    @Bean
    public ApprovalHandler calendarDayApproval(ObjectProvider<CalendarSettings> calendar) {
        return handler(CalendarRequests.DAY_KIND, (p, checker) -> {
            calendar.getObject().applyDay(p);
            return p.get("date").asText();
        });
    }

    /** Checked again when approved: the processing date must not have moved, nor the system date fallen behind. */
    @Bean
    public ApprovalHandler businessDateAheadApproval(ObjectProvider<BusinessDateService> days) {
        return handler(CloseOfBusiness.AHEAD_KIND, (p, checker) -> days.getObject()
                .close(checker.username(), LocalDate.parse(p.get("from").asText()), true, false).date().toString());
    }

    private interface Apply {
        String apply(JsonNode payload, StaffPrincipal checker);
    }

    private static ApprovalHandler handler(String kind, Apply apply) {
        return new ApprovalHandler() {
            @Override
            public String kind() {
                return kind;
            }

            @Override
            public Role checkerRole() {
                return Role.OPERATIONS;
            }

            @Override
            public String apply(JsonNode payload, UUID makerId, StaffPrincipal checker) {
                return apply.apply(payload, checker);
            }
        };
    }
}
