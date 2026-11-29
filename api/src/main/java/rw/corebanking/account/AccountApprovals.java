package rw.corebanking.account;

import com.fasterxml.jackson.databind.JsonNode;
import java.util.UUID;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import rw.corebanking.approval.ApprovalHandler;
import rw.corebanking.security.Role;
import rw.corebanking.security.StaffPrincipal;

/** Who authorises what on accounts. The service is looked up when used: it needs the approvals itself. */
@Configuration
public class AccountApprovals {

    private interface Apply {
        String apply(AccountService s, JsonNode payload, UUID maker, StaffPrincipal checker);
    }

    private static ApprovalHandler handler(ObjectProvider<AccountService> s, String kind, Role role, Apply apply, boolean releasesOnReject) {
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
                if (releasesOnReject) {
                    s.getObject().openingRejected(payload);
                }
            }
        };
    }

    @Bean
    public ApprovalHandler accountOpeningApproval(ObjectProvider<AccountService> s) {
        return handler(s, AccountService.OPEN_KIND, Role.BRANCH_MANAGER, (a, p, m, c) -> a.approveOpening(p, c), true);
    }

    @Bean
    public ApprovalHandler accountOpeningHighRiskApproval(ObjectProvider<AccountService> s) {
        return handler(s, AccountService.OPEN_HIGH_RISK_KIND, Role.COMPLIANCE, (a, p, m, c) -> a.approveOpening(p, c), true);
    }

    @Bean
    public ApprovalHandler transferApproval(ObjectProvider<AccountService> s) {
        return handler(s, AccountService.TRANSFER_KIND, Role.BRANCH_MANAGER, (a, p, m, c) -> a.approveTransfer(p, m, c), false);
    }

    @Bean
    public ApprovalHandler holdReleaseApproval(ObjectProvider<AccountService> s) {
        return handler(s, AccountService.HOLD_RELEASE_KIND, Role.BRANCH_MANAGER, (a, p, m, c) -> a.applyHoldRelease(p, c), false);
    }

    @Bean
    public ApprovalHandler accountRestrictionApproval(ObjectProvider<AccountService> s) {
        return handler(s, AccountService.RESTRICTION_KIND, Role.COMPLIANCE, (a, p, m, c) -> a.applyRestriction(p), false);
    }

    @Bean
    public ApprovalHandler accountReactivationApproval(ObjectProvider<AccountService> s) {
        return handler(s, AccountService.REACTIVATION_KIND, Role.BRANCH_MANAGER, (a, p, m, c) -> a.applyReactivation(p), false);
    }

    @Bean
    public ApprovalHandler accountClosureApproval(ObjectProvider<AccountService> s) {
        return handler(s, AccountService.CLOSURE_KIND, Role.BRANCH_MANAGER, (a, p, m, c) -> a.applyClosure(p, m, c), false);
    }

    @Bean
    public ApprovalHandler accountReversalApproval(ObjectProvider<AccountService> s) {
        return handler(s, AccountService.REVERSAL_KIND, Role.BRANCH_MANAGER, (a, p, m, c) -> a.applyReversal(p, m, c), false);
    }
}
