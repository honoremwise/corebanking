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

    private final LoanService loans;
    private final Collateral collateral;

    public LoanController(LoanService loans, Collateral collateral) {
        this.loans = loans;
        this.collateral = collateral;
    }

    public record RepayIn(BigDecimal amount) {}

    public record ReasonIn(String reason) {}

    @GetMapping("/api/loan-products")
    @PreAuthorize("hasAuthority('loan.view')")
    public List<Map<String, Object>> products() {
        return loans.products();
    }

    @PostMapping("/api/loan-products")
    @PreAuthorize("hasAuthority('loan.product.manage')")
    @ResponseStatus(HttpStatus.CREATED)
    public Map<String, Object> requestProduct(@RequestBody LoanService.ProductIn in) {
        return Map.of("approval_id", loans.requestProduct(in, CurrentStaff.get()));
    }

    @PutMapping("/api/loan-products/{code}")
    @PreAuthorize("hasAuthority('loan.product.manage')")
    @ResponseStatus(HttpStatus.CREATED)
    public Map<String, Object> changeProduct(@PathVariable String code, @RequestBody LoanService.ProductIn in) {
        LoanService.ProductIn withCode = new LoanService.ProductIn(code, in.name(), in.method(), in.interestRate(), in.minAmount(), in.maxAmount(),
                in.minTerm(), in.maxTerm(), in.graceMonths(), in.feePercent(), in.gls(), in.classes(), in.status());
        return Map.of("approval_id", loans.requestProduct(withCode, true, CurrentStaff.get()));
    }

    @GetMapping("/api/loan-products/gl-roles")
    @PreAuthorize("hasAuthority('loan.view')")
    public List<Map<String, Object>> glRoles() {
        return loans.glRoles();
    }

    @GetMapping("/api/loan-classes")
    @PreAuthorize("hasAuthority('loan.view')")
    public List<Map<String, Object>> classes() {
        return loans.classes();
    }

    @PutMapping("/api/loan-classes")
    @PreAuthorize("hasAuthority('loan.classes.change')")
    @ResponseStatus(HttpStatus.CREATED)
    public Map<String, Object> requestClasses(@RequestBody List<LoanService.ClassIn> in) {
        return Map.of("approval_id", loans.requestClasses(in, CurrentStaff.get()));
    }

    @GetMapping("/api/loans")
    @PreAuthorize("hasAuthority('loan.view')")
    public List<Map<String, Object>> list(@RequestParam(required = false) UUID customer, @RequestParam(required = false) String status,
                                          @RequestParam(required = false) String q) {
        return loans.list(customer, status, q);
    }

    @GetMapping("/api/loans/portfolio")
    @PreAuthorize("hasAuthority('loan.view')")
    public Map<String, Object> portfolio() {
        return loans.portfolio();
    }

    @GetMapping("/api/loans/{id}")
    @PreAuthorize("hasAuthority('loan.view')")
    public Map<String, Object> get(@PathVariable UUID id) {
        return loans.get(id);
    }

    @PostMapping("/api/loans/preview")
    @PreAuthorize("hasAuthority('loan.view')")
    public Map<String, Object> preview(@RequestBody LoanService.PreviewIn in) {
        return loans.preview(in);
    }

    @PostMapping("/api/loans")
    @PreAuthorize("hasAuthority('loan.apply')")
    @ResponseStatus(HttpStatus.CREATED)
    public Map<String, Object> apply(@RequestBody LoanService.ApplyIn in) {
        return loans.apply(in, CurrentStaff.get());
    }

    @PostMapping("/api/loans/{id}/repayments")
    @PreAuthorize("hasAuthority('loan.repay')")
    public Map<String, Object> repay(@PathVariable UUID id, @RequestBody RepayIn in) {
        return loans.repay(id, in.amount(), CurrentStaff.get());
    }

    @PostMapping("/api/loans/{id}/write-off")
    @PreAuthorize("hasAuthority('loan.write_off')")
    @ResponseStatus(HttpStatus.CREATED)
    public Map<String, Object> writeOff(@PathVariable UUID id, @RequestBody ReasonIn in) {
        return Map.of("approval_id", loans.requestWriteOff(id, in.reason(), CurrentStaff.get()));
    }

    @PostMapping("/api/loans/{id}/collateral")
    @PreAuthorize("hasAuthority('loan.collateral')")
    @ResponseStatus(HttpStatus.CREATED)
    public Map<String, Object> addCollateral(@PathVariable UUID id, @RequestBody Collateral.In in) {
        return collateral.add(id, in, CurrentStaff.get());
    }

    @PostMapping("/api/loans/{id}/collateral/{item}/release")
    @PreAuthorize("hasAuthority('loan.collateral')")
    @ResponseStatus(HttpStatus.CREATED)
    public Map<String, Object> releaseCollateral(@PathVariable UUID id, @PathVariable UUID item, @RequestBody ReasonIn in) {
        return Map.of("approval_id", collateral.requestRelease(id, item, in.reason(), CurrentStaff.get()));
    }

    @PostMapping("/api/loans/{id}/restructure")
    @PreAuthorize("hasAuthority('loan.restructure')")
    @ResponseStatus(HttpStatus.CREATED)
    public Map<String, Object> restructure(@PathVariable UUID id, @RequestBody LoanService.RestructureIn in) {
        return Map.of("approval_id", loans.requestRestructure(id, in, CurrentStaff.get()));
    }
}
