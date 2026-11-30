package rw.corebanking.fx;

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
public class FxConfig {

    private interface Apply {
        String apply(FxService s, JsonNode payload, UUID maker, StaffPrincipal checker);
    }

    private static ApprovalHandler handler(ObjectProvider<FxService> s, String kind, Role role, Apply apply) {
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
                return apply.apply(s.getObject(), payload, makerId, checker);
            }
        };
    }

    @Bean
    public ApprovalHandler fxRatesApproval(ObjectProvider<FxService> s) {
        return handler(s, FxService.RATES_KIND, Role.FINANCE, FxService::approveRates);
    }

    @Bean
    public ApprovalHandler fxExchangeApproval(ObjectProvider<FxService> s) {
        return handler(s, FxService.EXCHANGE_KIND, Role.BRANCH_MANAGER, FxService::approveExchange);
    }

    /** Last of the day's postings: every currency position valued at the closing day's mid rate. */
    @Bean
    public EndOfDayJob revaluationJob(FxService fx) {
        return new EndOfDayJob() {
            @Override
            public String name() {
                return "Currency revaluation";
            }

            @Override
            public int order() {
                return 90;
            }

            @Override
            public String run(LocalDate closing, LocalDate next) {
                return fx.revalue(closing) + " currency positions revalued";
            }
        };
    }
}
