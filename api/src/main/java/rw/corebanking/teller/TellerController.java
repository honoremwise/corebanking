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
    @PreAuthorize("hasAuthority('teller.view')")
    public Map<String, Object> desk() {
        return tellers.desk(CurrentStaff.get());
    }

    public record AmountIn(BigDecimal amount, String direction, BigDecimal counted, String currency, Map<String, BigDecimal> foreign,
                           Map<String, BigDecimal> foreignCounted) {}

    @PostMapping("/api/teller/till/open")
    @PreAuthorize("hasAuthority('teller.till')")
    @ResponseStatus(HttpStatus.CREATED)
    public Map<String, Object> open(@RequestBody AmountIn in) {
        return Map.of("approval_id", tellers.requestOpen(in.amount(), in.foreign(), CurrentStaff.get()));
    }

    @PostMapping("/api/teller/till/close")
    @PreAuthorize("hasAuthority('teller.till')")
    @ResponseStatus(HttpStatus.CREATED)
    public Map<String, Object> close(@RequestBody AmountIn in) {
        return Map.of("approval_id", tellers.requestClose(in.counted(), in.foreignCounted(), CurrentStaff.get()));
    }

    @PostMapping("/api/teller/deposit")
    @PreAuthorize("hasAuthority('teller.cash')")
    @ResponseStatus(HttpStatus.CREATED)
    public Map<String, Object> deposit(@RequestBody TellerService.CashIn in) {
        return tellers.cash(true, in, CurrentStaff.get());
    }

    @PostMapping("/api/teller/withdrawal")
    @PreAuthorize("hasAuthority('teller.cash')")
    @ResponseStatus(HttpStatus.CREATED)
    public Map<String, Object> withdrawal(@RequestBody TellerService.CashIn in) {
        return tellers.cash(false, in, CurrentStaff.get());
    }

    @PostMapping("/api/teller/vault")
    @PreAuthorize("hasAuthority('teller.vault')")
    @ResponseStatus(HttpStatus.CREATED)
    public Map<String, Object> vault(@RequestBody AmountIn in) {
        return Map.of("approval_id", tellers.requestVault(in.direction(), in.amount(), in.currency(), CurrentStaff.get()));
    }
}
