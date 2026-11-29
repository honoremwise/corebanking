package rw.corebanking.teller;

import com.fasterxml.jackson.databind.JsonNode;
import java.util.UUID;
import java.util.function.Consumer;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import rw.corebanking.approval.ApprovalHandler;
import rw.corebanking.security.Role;
import rw.corebanking.security.StaffPrincipal;

/** Vault cash: the branch manager approves. Tills and cash above the limit: the head teller. */
@Configuration
public class TellerApprovals {

    private interface Apply {
        String apply(TellerService t, JsonNode p, UUID maker, StaffPrincipal checker);
    }

    private static ApprovalHandler handler(ObjectProvider<TellerService> t, String kind, Role role, Apply apply,
                                           java.util.function.BiConsumer<TellerService, JsonNode> onReject) {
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
                return apply.apply(t.getObject(), payload, makerId, checker);
            }

            @Override
            public void rejected(JsonNode payload, String reason, boolean withdrawn) {
                if (onReject != null) {
                    onReject.accept(t.getObject(), payload);
                }
            }
        };
    }

    @Bean
    public ApprovalHandler vaultCashApproval(ObjectProvider<TellerService> t) {
        return handler(t, TellerService.VAULT_KIND, Role.BRANCH_MANAGER, TellerService::applyVault, null);
    }

    @Bean
    public ApprovalHandler tillOpenApproval(ObjectProvider<TellerService> t) {
        return handler(t, TellerService.TILL_OPEN_KIND, Role.HEAD_TELLER, TellerService::applyOpen, TellerService::openingRejected);
    }

    @Bean
    public ApprovalHandler tillCloseApproval(ObjectProvider<TellerService> t) {
        return handler(t, TellerService.TILL_CLOSE_KIND, Role.HEAD_TELLER, TellerService::applyClose, TellerService::closingRejected);
    }

    @Bean
    public ApprovalHandler cashAboveLimitApproval(ObjectProvider<TellerService> t) {
        return handler(t, TellerService.CASH_KIND, Role.HEAD_TELLER, TellerService::applyCash, null);
    }
}
