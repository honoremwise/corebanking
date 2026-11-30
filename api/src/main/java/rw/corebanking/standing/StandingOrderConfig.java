package rw.corebanking.standing;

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

@Configuration
public class StandingOrderConfig {

    @Bean
    public ApprovalHandler standingOrderApproval(ObjectProvider<StandingOrderService> s) {
        return new ApprovalHandler() {
            @Override
            public String kind() {
                return StandingOrderService.KIND;
            }

            @Override
            public Role checkerRole() {
                return Role.BRANCH_MANAGER;
            }

            @Override
            public String apply(JsonNode payload, UUID makerId, StaffPrincipal checker) {
                return s.getObject().approve(payload, checker);
            }

            @Override
            public void rejected(JsonNode payload, String reason, boolean withdrawn) {
                s.getObject().rejected(payload);
            }
        };
    }

    /** After interest and overdraft interest, before the month's charges (30): customers' orders are paid first. */
    @Bean
    public EndOfDayJob standingOrderJob(StandingOrderService orders) {
        return new EndOfDayJob() {
            @Override
            public String name() {
                return "Standing orders";
            }

            @Override
            public int order() {
                return 25;
            }

            @Override
            public String run(LocalDate closing, LocalDate next) {
                int[] r = orders.run(closing, closing);
                return r[0] + " paid, " + r[1] + " short of funds";
            }
        };
    }
}
