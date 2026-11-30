package rw.corebanking.loan;

import com.fasterxml.jackson.databind.JsonNode;
import java.util.UUID;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import rw.corebanking.approval.ApprovalHandler;
import rw.corebanking.security.Role;
import rw.corebanking.security.StaffPrincipal;

/** Who authorises what in lending. */
@Configuration
public class LoanApprovals {

    private interface Apply {
        String apply(LoanService s, JsonNode payload, UUID maker, StaffPrincipal checker);
    }

    private static ApprovalHandler handler(ObjectProvider<LoanService> s, String kind, Role role, Apply apply, boolean application) {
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

            @Override
            public void rejected(JsonNode payload, String reason, boolean withdrawn) {
                if (application) {
                    s.getObject().loanRejected(payload);
                }
            }
        };
    }

    @Bean
    public ApprovalHandler loanProductApproval(ObjectProvider<LoanService> s) {
        return handler(s, LoanService.PRODUCT_KIND, Role.FINANCE, (l, p, m, c) -> l.approveProduct(p), false);
    }

    @Bean
    public ApprovalHandler loanClassesApproval(ObjectProvider<LoanService> s) {
        return handler(s, LoanService.CLASSES_KIND, Role.FINANCE, (l, p, m, c) -> l.approveClasses(p), false);
    }

    @Bean
    public ApprovalHandler loanApplicationApproval(ObjectProvider<LoanService> s) {
        return handler(s, LoanService.APPROVAL_KIND, Role.CREDIT_MANAGER, (l, p, m, c) -> l.approveLoan(p, c), true);
    }

    @Bean
    public ApprovalHandler loanRestructureApproval(ObjectProvider<LoanService> s) {
        return handler(s, LoanService.RESTRUCTURE_KIND, Role.CREDIT_MANAGER, (l, p, m, c) -> l.approveRestructure(p), false);
    }

    @Bean
    public ApprovalHandler collateralReleaseApproval(ObjectProvider<Collateral> s) {
        return new ApprovalHandler() {
            @Override
            public String kind() {
                return Collateral.RELEASE_KIND;
            }

            @Override
            public Role checkerRole() {
                return Role.CREDIT_MANAGER;
            }

            @Override
            public String apply(JsonNode payload, UUID makerId, StaffPrincipal checker) {
                return s.getObject().approveRelease(payload, checker);
            }
        };
    }

    @Bean
    public ApprovalHandler loanWriteOffApproval(ObjectProvider<LoanService> s) {
        return handler(s, LoanService.WRITE_OFF_KIND, Role.FINANCE, (l, p, m, c) -> l.approveWriteOff(p, m, c), false);
    }
}
