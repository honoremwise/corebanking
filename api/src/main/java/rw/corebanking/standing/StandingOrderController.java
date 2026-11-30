package rw.corebanking.standing;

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
public class StandingOrderController {

    private final StandingOrderService orders;

    public StandingOrderController(StandingOrderService orders) {
        this.orders = orders;
    }

    @GetMapping("/api/standing-orders")
    @PreAuthorize("hasAuthority('standing_order.view')")
    public List<Map<String, Object>> list(@RequestParam(required = false) UUID account, @RequestParam(required = false) String status) {
        return orders.list(account, status);
    }

    @GetMapping("/api/standing-orders/{id}/runs")
    @PreAuthorize("hasAuthority('standing_order.view')")
    public List<Map<String, Object>> runs(@PathVariable UUID id) {
        return orders.runs(id);
    }

    @PostMapping("/api/standing-orders")
    @PreAuthorize("hasAuthority('standing_order.create')")
    @ResponseStatus(HttpStatus.CREATED)
    public Map<String, Object> create(@RequestBody StandingOrderService.OrderIn in) {
        return orders.create(in, CurrentStaff.get());
    }

    @PostMapping("/api/standing-orders/{id}/cancel")
    @PreAuthorize("hasAuthority('standing_order.cancel')")
    public Map<String, Object> cancel(@PathVariable UUID id) {
        orders.cancel(id, CurrentStaff.get());
        return Map.of("cancelled", true);
    }
}
