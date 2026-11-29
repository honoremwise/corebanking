package rw.corebanking.product;

import com.fasterxml.jackson.databind.JsonNode;
import java.util.UUID;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import rw.corebanking.approval.ApprovalHandler;
import rw.corebanking.security.Role;
import rw.corebanking.security.StaffPrincipal;

/** New and changed products and charges: another finance officer approves. */
@Configuration
public class ProductApprovals {

    @Bean
    public ApprovalHandler productSetupApproval(ObjectProvider<ProductService> products) {
        return handler(ProductService.PRODUCT_KIND, p -> products.getObject().applyProduct(p));
    }

    @Bean
    public ApprovalHandler chargeSetupApproval(ObjectProvider<ProductService> products) {
        return handler(ProductService.CHARGE_KIND, p -> products.getObject().applyCharge(p));
    }

    static ApprovalHandler handler(String kind, java.util.function.Function<JsonNode, String> apply) {
        return new ApprovalHandler() {
            @Override
            public String kind() {
                return kind;
            }

            @Override
            public Role checkerRole() {
                return Role.FINANCE;
            }

            @Override
            public String apply(JsonNode payload, UUID makerId, StaffPrincipal checker) {
                return apply.apply(payload);
            }
        };
    }
}
