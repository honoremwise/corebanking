package rw.corebanking.credit;

import com.fasterxml.jackson.databind.JsonNode;
import java.time.LocalDate;
import java.util.UUID;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import rw.corebanking.approval.ApprovalHandler;
import rw.corebanking.calendar.EndOfDayJob;
import rw.corebanking.security.Role;
import rw.corebanking.security.StaffPrincipal;

/** Who approves overdrafts and the bank's limits, and the overdraft step of close of business. */
@Configuration
public class CreditConfig {

    private static ApprovalHandler handler(String kind, Role role, java.util.function.Function<JsonNode, String> apply) {
        return new ApprovalHandler() {
            @Override
            public String kind() {
                return kind;
            }

            @Override
            public Role checkerRole() {
                return role;
            }

            @Override
            public String apply(JsonNode payload, UUID makerId, StaffPrincipal checker) {
                return apply.apply(payload);
            }
        };
    }

    @Bean
    public ApprovalHandler overdraftApproval(ObjectProvider<OverdraftService> s) {
        return handler(OverdraftService.OVERDRAFT_KIND, Role.CREDIT_MANAGER, p -> s.getObject().approve(p));
    }

    @Bean
    public ApprovalHandler bankLimitsApproval(ObjectProvider<OverdraftService> s) {
        return handler(OverdraftService.LIMITS_KIND, Role.FINANCE, p -> s.getObject().approveLimits(p));
    }

    /**
     * After account interest (10) and before deposits mature (20): each calendar day, debit interest accrues on
     * overdrawn accounts and expired limits fall to 0; at month end the interest is charged. Then excesses are dated.
     */
    @Bean
    public EndOfDayJob overdraftJob(OverdraftService overdrafts) {
        return new EndOfDayJob() {
            @Override
            public String name() {
                return "Overdrafts";
            }

            @Override
            public int order() {
                return 12;
            }

            @Override
            public String run(LocalDate closing, LocalDate next) {
                int charged = 0;
                int expired = 0;
                int accrued = 0;
                for (LocalDate d = closing; d.isBefore(next); d = d.plusDays(1)) {
                    accrued = overdrafts.accrue(d);
                    if (d.plusDays(1).getMonthValue() != d.getMonthValue()) {
                        charged += overdrafts.charge(closing, d);
                    }
                    expired += overdrafts.expire(d.plusDays(1));
                }
                int excess = overdrafts.excesses(next.minusDays(1));
                return accrued + " overdrawn accounts accrued, " + charged + " charged, " + expired + " limits expired, " + excess + " new excesses";
            }
        };
    }
}
