package rw.corebanking.cheque;

import com.fasterxml.jackson.databind.JsonNode;
import java.time.LocalDate;
import java.util.List;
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
public class ChequeController {

    static final String SERVICE = "hasAnyRole('CUSTOMER_SERVICE', 'BRANCH_MANAGER')";
    static final String MOVERS = "hasAnyRole('CUSTOMER_SERVICE', 'BRANCH_MANAGER', 'TELLER', 'HEAD_TELLER')";

    private final ChequeService cheques;
    private final BusinessDateService days;

    public ChequeController(ChequeService cheques, BusinessDateService days) {
        this.cheques = cheques;
        this.days = days;
    }

    public record BookIn(Integer leaves) {}

    public record StopIn(Integer fromNumber, Integer toNumber, String reason) {}

    public record LiftIn(Integer number, String reason) {}

    @PostMapping("/api/accounts/{id}/cheque-books")
    @PreAuthorize(SERVICE)
    @ResponseStatus(HttpStatus.CREATED)
    public Map<String, Object> issue(@PathVariable UUID id, @RequestBody(required = false) BookIn in) {
        return cheques.issueBook(id, in == null ? null : in.leaves(), CurrentStaff.get());
    }

    @GetMapping("/api/accounts/{id}/cheques")
    @PreAuthorize("hasAnyRole('CUSTOMER_SERVICE', 'BRANCH_MANAGER', 'TELLER', 'HEAD_TELLER', 'COMPLIANCE', 'AUDITOR', 'CREDIT_OFFICER', 'CREDIT_MANAGER', 'FINANCE')")
    public Map<String, Object> forAccount(@PathVariable UUID id) {
        return cheques.forAccount(id);
    }

    @PostMapping("/api/accounts/{id}/cheques/stop")
    @PreAuthorize(SERVICE)
    public Map<String, Object> stop(@PathVariable UUID id, @RequestBody StopIn in) {
        return cheques.stop(id, in.fromNumber(), in.toNumber(), in.reason(), CurrentStaff.get());
    }

    @PostMapping("/api/accounts/{id}/cheques/lift")
    @PreAuthorize(SERVICE)
    @ResponseStatus(HttpStatus.CREATED)
    public Map<String, Object> lift(@PathVariable UUID id, @RequestBody LiftIn in) {
        return Map.of("approval_id", cheques.requestLift(id, in.number(), in.reason(), CurrentStaff.get()));
    }

    @PostMapping("/api/cheques/present")
    @PreAuthorize(MOVERS)
    public Map<String, Object> present(@RequestBody ChequeService.PresentIn in) {
        return cheques.present(in, CurrentStaff.get());
    }

    @GetMapping("/api/cheques/returned")
    @PreAuthorize("hasAnyRole('BRANCH_MANAGER', 'COMPLIANCE', 'AUDITOR', 'FINANCE', 'CREDIT_MANAGER')")
    public List<Map<String, Object>> returned(@RequestParam(required = false) LocalDate from, @RequestParam(required = false) LocalDate to) {
        LocalDate t = to == null ? days.current().date() : to;
        return cheques.returned(from == null ? t.minusDays(30) : from, t);
    }

    @Bean
    public static ApprovalHandler chequePaymentApproval(ObjectProvider<ChequeService> s) {
        return new ApprovalHandler() {
            @Override
            public String kind() {
                return ChequeService.PAY_KIND;
            }

            @Override
            public Role checkerRole() {
                return Role.BRANCH_MANAGER;
            }

            @Override
            public String apply(JsonNode payload, UUID makerId, StaffPrincipal checker) {
                return s.getObject().approvePayment(payload, makerId, checker);
            }

            @Override
            public void rejected(JsonNode payload, String reason, boolean withdrawn) {
                s.getObject().paymentRejected(payload, reason);
            }
        };
    }

    @Bean
    public static ApprovalHandler chequeStopLiftApproval(ObjectProvider<ChequeService> s) {
        return new ApprovalHandler() {
            @Override
            public String kind() {
                return ChequeService.LIFT_KIND;
            }

            @Override
            public Role checkerRole() {
                return Role.BRANCH_MANAGER;
            }

            @Override
            public String apply(JsonNode payload, UUID makerId, StaffPrincipal checker) {
                return s.getObject().approveLift(payload, checker);
            }
        };
    }
}
