package rw.corebanking.fx;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import rw.corebanking.security.CurrentStaff;

@RestController
public class FxController {

    static final String MOVERS = "hasAnyRole('CUSTOMER_SERVICE', 'BRANCH_MANAGER', 'TELLER', 'HEAD_TELLER')";

    private final FxService fx;

    public FxController(FxService fx) {
        this.fx = fx;
    }

    @GetMapping("/api/currencies")
    @PreAuthorize("isAuthenticated()")
    public List<Map<String, Object>> currencies() {
        return fx.currencies();
    }

    @GetMapping("/api/currencies/{code}/rates")
    @PreAuthorize("isAuthenticated()")
    public List<Map<String, Object>> history(@PathVariable String code) {
        return fx.history(code);
    }

    @PostMapping("/api/exchange-rates")
    @PreAuthorize("hasRole('FINANCE')")
    @ResponseStatus(HttpStatus.CREATED)
    public Map<String, Object> rates(@RequestBody FxService.RatesIn in) {
        return Map.of("approval_id", fx.requestRates(in, CurrentStaff.get()));
    }

    @GetMapping("/api/fx/quote")
    @PreAuthorize(MOVERS)
    public Map<String, Object> quote(@RequestParam UUID from, @RequestParam UUID to, @RequestParam BigDecimal amount) {
        return fx.quote(from, to, amount);
    }

    @PostMapping("/api/fx/exchange")
    @PreAuthorize(MOVERS)
    public Map<String, Object> exchange(@RequestBody FxService.ExchangeIn in) {
        return fx.exchange(in, CurrentStaff.get());
    }
}
