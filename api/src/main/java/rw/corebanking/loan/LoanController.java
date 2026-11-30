package rw.corebanking.loan;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import rw.corebanking.security.CurrentStaff;

@RestController
public class LoanController {

    static final String READERS = "hasAnyRole('CREDIT_OFFICER', 'CREDIT_MANAGER', 'BRANCH_MANAGER', 'CUSTOMER_SERVICE', 'TELLER', "
            + "'HEAD_TELLER', 'COMPLIANCE', 'AUDITOR', 'FINANCE')";
    static final String REPAYERS = "hasAnyRole('CREDIT_OFFICER', 'CUSTOMER_SERVICE', 'TELLER', 'HEAD_TELLER', 'BRANCH_MANAGER')";

    private final LoanService loans;

    public LoanController(LoanService loans) {
        this.loans = loans;
    }

    public record RepayIn(BigDecimal amount) {}

    public record ReasonIn(String reason) {}

    @GetMapping("/api/loan-products")
    @PreAuthorize(READERS)
    public List<Map<String, Object>> products() {
        return loans.products();
    }

    @PostMapping("/api/loan-products")
    @PreAuthorize("hasRole('FINANCE')")
    @ResponseStatus(HttpStatus.CREATED)
    public Map<String, Object> requestProduct(@RequestBody LoanService.ProductIn in) {
        return Map.of("approval_id", loans.requestProduct(in, CurrentStaff.get()));
    }

    @GetMapping("/api/loan-classes")
    @PreAuthorize(READERS)
    public List<Map<String, Object>> classes() {
        return loans.classes();
    }

    @PutMapping("/api/loan-classes")
    @PreAuthorize("hasRole('FINANCE')")
    @ResponseStatus(HttpStatus.CREATED)
    public Map<String, Object> requestClasses(@RequestBody List<LoanService.ClassIn> in) {
        return Map.of("approval_id", loans.requestClasses(in, CurrentStaff.get()));
    }

    @GetMapping("/api/loans")
    @PreAuthorize(READERS)
    public List<Map<String, Object>> list(@RequestParam(required = false) UUID customer, @RequestParam(required = false) String status,
                                          @RequestParam(required = false) String q) {
        return loans.list(customer, status, q);
    }

    @GetMapping("/api/loans/portfolio")
    @PreAuthorize(READERS)
    public Map<String, Object> portfolio() {
        return loans.portfolio();
    }

    @GetMapping("/api/loans/{id}")
    @PreAuthorize(READERS)
    public Map<String, Object> get(@PathVariable UUID id) {
        return loans.get(id);
    }

    @PostMapping("/api/loans/preview")
    @PreAuthorize(READERS)
    public Map<String, Object> preview(@RequestBody LoanService.PreviewIn in) {
        return loans.preview(in);
    }

    @PostMapping("/api/loans")
    @PreAuthorize("hasRole('CREDIT_OFFICER')")
    @ResponseStatus(HttpStatus.CREATED)
    public Map<String, Object> apply(@RequestBody LoanService.ApplyIn in) {
        return loans.apply(in, CurrentStaff.get());
    }

    @PostMapping("/api/loans/{id}/repayments")
    @PreAuthorize(REPAYERS)
    public Map<String, Object> repay(@PathVariable UUID id, @RequestBody RepayIn in) {
        return loans.repay(id, in.amount(), CurrentStaff.get());
    }

    @PostMapping("/api/loans/{id}/write-off")
    @PreAuthorize("hasRole('CREDIT_MANAGER')")
    @ResponseStatus(HttpStatus.CREATED)
    public Map<String, Object> writeOff(@PathVariable UUID id, @RequestBody ReasonIn in) {
        return Map.of("approval_id", loans.requestWriteOff(id, in.reason(), CurrentStaff.get()));
    }
}
