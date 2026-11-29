package rw.corebanking.teller;

import java.math.BigDecimal;
import java.util.Map;
import org.springframework.http.HttpStatus;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import rw.corebanking.security.CurrentStaff;

@RestController
public class TellerController {

    private final TellerService tellers;

    public TellerController(TellerService tellers) {
        this.tellers = tellers;
    }

    @GetMapping("/api/teller")
    @PreAuthorize("hasAnyRole('TELLER', 'HEAD_TELLER', 'BRANCH_MANAGER', 'AUDITOR')")
    public Map<String, Object> desk() {
        return tellers.desk(CurrentStaff.get());
    }

    public record AmountIn(BigDecimal amount, String direction, BigDecimal counted) {}

    @PostMapping("/api/teller/till/open")
    @PreAuthorize("hasAnyRole('TELLER', 'HEAD_TELLER')")
    @ResponseStatus(HttpStatus.CREATED)
    public Map<String, Object> open(@RequestBody AmountIn in) {
        return Map.of("approval_id", tellers.requestOpen(in.amount(), CurrentStaff.get()));
    }

    @PostMapping("/api/teller/till/close")
    @PreAuthorize("hasAnyRole('TELLER', 'HEAD_TELLER')")
    @ResponseStatus(HttpStatus.CREATED)
    public Map<String, Object> close(@RequestBody AmountIn in) {
        return Map.of("approval_id", tellers.requestClose(in.counted(), CurrentStaff.get()));
    }

    @PostMapping("/api/teller/deposit")
    @PreAuthorize("hasAnyRole('TELLER', 'HEAD_TELLER')")
    @ResponseStatus(HttpStatus.CREATED)
    public Map<String, Object> deposit(@RequestBody TellerService.CashIn in) {
        return tellers.cash(true, in, CurrentStaff.get());
    }

    @PostMapping("/api/teller/withdrawal")
    @PreAuthorize("hasAnyRole('TELLER', 'HEAD_TELLER')")
    @ResponseStatus(HttpStatus.CREATED)
    public Map<String, Object> withdrawal(@RequestBody TellerService.CashIn in) {
        return tellers.cash(false, in, CurrentStaff.get());
    }

    @PostMapping("/api/teller/vault")
    @PreAuthorize("hasRole('HEAD_TELLER')")
    @ResponseStatus(HttpStatus.CREATED)
    public Map<String, Object> vault(@RequestBody AmountIn in) {
        return Map.of("approval_id", tellers.requestVault(in.direction(), in.amount(), CurrentStaff.get()));
    }
}
