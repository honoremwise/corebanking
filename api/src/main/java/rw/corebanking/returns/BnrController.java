package rw.corebanking.returns;

import java.time.LocalDate;
import java.util.Map;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import rw.corebanking.calendar.BusinessDateService;

@RestController
public class BnrController {

    static final String READERS = "hasAnyRole('FINANCE', 'AUDITOR', 'COMPLIANCE', 'CREDIT_MANAGER')";

    private final BnrReturns returns;
    private final BusinessDateService days;

    public BnrController(BnrReturns returns, BusinessDateService days) {
        this.returns = returns;
        this.days = days;
    }

    private LocalDate asOf(LocalDate d) {
        return d == null ? days.current().date() : d;
    }

    @GetMapping("/api/returns/prudential")
    @PreAuthorize(READERS)
    public Map<String, Object> prudential(@RequestParam(required = false) LocalDate date) {
        return returns.prudential(asOf(date));
    }

    @GetMapping("/api/returns/loan-classification")
    @PreAuthorize(READERS)
    public Map<String, Object> loans() {
        return returns.loanClassification();
    }

    @GetMapping("/api/returns/large-exposures")
    @PreAuthorize(READERS)
    public Map<String, Object> exposures(@RequestParam(required = false) LocalDate date) {
        return returns.largeExposures(asOf(date));
    }

    @GetMapping("/api/returns/deposits")
    @PreAuthorize(READERS)
    public Map<String, Object> deposits(@RequestParam(required = false) LocalDate date) {
        return returns.deposits(asOf(date));
    }

    @GetMapping("/api/returns/fx-position")
    @PreAuthorize(READERS)
    public Map<String, Object> fx(@RequestParam(required = false) LocalDate date) {
        return returns.fxPosition(asOf(date));
    }
}
