package rw.corebanking.customer;

import com.fasterxml.jackson.databind.JsonNode;
import java.util.UUID;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import rw.corebanking.approval.ApprovalHandler;
import rw.corebanking.security.Role;
import rw.corebanking.security.StaffPrincipal;

/** A new customer becomes ACTIVE when someone in compliance, other than the person who opened it, approves. */
@Configuration
public class CustomerApprovals {

    @Bean
    public ApprovalHandler customerOnboarding(CustomerService customers) {
        return new ApprovalHandler() {
            @Override
            public String kind() {
                return CustomerService.KIND;
            }

            @Override
            public Role checkerRole() {
                return Role.COMPLIANCE;
            }

            @Override
            public String apply(JsonNode payload, UUID makerId, StaffPrincipal checker) {
                return customers.approve(UUID.fromString(payload.get("customer_id").asText()), checker);
            }

            @Override
            public void rejected(JsonNode payload, String reason, boolean withdrawn) {
                customers.rejected(UUID.fromString(payload.get("customer_id").asText()), reason, withdrawn);
            }
        };
    }
}
