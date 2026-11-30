package rw.corebanking.credit;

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
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import rw.corebanking.security.CurrentStaff;

@RestController
public class OverdraftController {

    static final String READERS = "hasAnyRole('CREDIT_OFFICER', 'CREDIT_MANAGER', 'BRANCH_MANAGER', 'CUSTOMER_SERVICE', 'COMPLIANCE', 'AUDITOR', 'FINANCE')";

    private final OverdraftService overdrafts;
    private final Exposure exposure;

    public OverdraftController(OverdraftService overdrafts, Exposure exposure) {
        this.overdrafts = overdrafts;
        this.exposure = exposure;
    }

    @GetMapping("/api/overdrafts")
    @PreAuthorize(READERS)
    public List<Map<String, Object>> list() {
        return overdrafts.list();
    }

    @PostMapping("/api/accounts/{id}/overdraft")
    @PreAuthorize("hasRole('CREDIT_OFFICER')")
    @ResponseStatus(HttpStatus.CREATED)
    public Map<String, Object> request(@PathVariable UUID id, @RequestBody OverdraftService.OverdraftIn in) {
        return Map.of("approval_id", overdrafts.request(id, in, CurrentStaff.get()));
    }

    @GetMapping("/api/customers/{id}/exposure")
    @PreAuthorize(READERS)
    public Map<String, Object> exposure(@PathVariable UUID id) {
        return Map.of("exposure", exposure.of(id), "single_obligor_limit", exposure.singleObligorLimit());
    }

    @GetMapping("/api/bank-limits")
    @PreAuthorize("isAuthenticated()")
    public Map<String, Object> limits() {
        return overdrafts.limits();
    }

    @PutMapping("/api/bank-limits")
    @PreAuthorize("hasRole('FINANCE')")
    @ResponseStatus(HttpStatus.CREATED)
    public Map<String, Object> requestLimits(@RequestBody OverdraftService.LimitsIn in) {
        return Map.of("approval_id", overdrafts.requestLimits(in, CurrentStaff.get()));
    }
}
