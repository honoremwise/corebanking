package rw.corebanking.tax;

import com.fasterxml.jackson.databind.JsonNode;
import java.time.LocalDate;
import java.util.Map;
import java.util.UUID;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.annotation.Bean;
import org.springframework.http.HttpStatus;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import rw.corebanking.approval.ApprovalHandler;
import rw.corebanking.calendar.BusinessDateService;
import rw.corebanking.security.CurrentStaff;
import rw.corebanking.security.Role;
import rw.corebanking.security.StaffPrincipal;

@RestController
public class TaxController {

    private final WithholdingTax tax;
    private final BusinessDateService days;

    public TaxController(WithholdingTax tax, BusinessDateService days) {
        this.tax = tax;
        this.days = days;
    }

    public record ExemptionIn(Boolean exempt, String reason) {}

    @GetMapping("/api/reports/withholding-tax")
    @PreAuthorize("hasAnyRole('FINANCE', 'AUDITOR')")
    public Map<String, Object> report(@RequestParam(required = false) LocalDate from, @RequestParam(required = false) LocalDate to) {
        LocalDate t = to == null ? days.current().date() : to;
        return tax.report(from == null ? t.withDayOfMonth(1) : from, t);
    }

    @PostMapping("/api/customers/{id}/tax-exemption")
    @PreAuthorize("hasAnyRole('CUSTOMER_SERVICE', 'COMPLIANCE')")
    @ResponseStatus(HttpStatus.CREATED)
    public Map<String, Object> exemption(@PathVariable UUID id, @RequestBody ExemptionIn in) {
        return Map.of("approval_id", tax.requestExemption(id, Boolean.TRUE.equals(in.exempt()), in.reason(), CurrentStaff.get()));
    }

    @Bean
    public static ApprovalHandler taxExemptionApproval(ObjectProvider<WithholdingTax> s) {
        return new ApprovalHandler() {
            @Override
            public String kind() {
                return WithholdingTax.EXEMPTION_KIND;
            }

            @Override
            public Role checkerRole() {
                return Role.FINANCE;
            }

            @Override
            public String apply(JsonNode payload, UUID makerId, StaffPrincipal checker) {
                return s.getObject().approveExemption(payload);
            }
        };
    }
}
