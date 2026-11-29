package rw.corebanking.account;

import java.math.BigDecimal;
import java.time.LocalDate;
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
public class AccountController {

    static final String READERS = "hasAnyRole('CUSTOMER_SERVICE', 'COMPLIANCE', 'BRANCH_MANAGER', 'TELLER', 'HEAD_TELLER', "
            + "'CREDIT_OFFICER', 'CREDIT_MANAGER', 'AUDITOR', 'FINANCE')";
    static final String SERVICE = "hasAnyRole('CUSTOMER_SERVICE', 'BRANCH_MANAGER')";
    static final String MOVERS = "hasAnyRole('CUSTOMER_SERVICE', 'BRANCH_MANAGER', 'TELLER', 'HEAD_TELLER')";

    private final AccountService accounts;

    public AccountController(AccountService accounts) {
        this.accounts = accounts;
    }

    @GetMapping("/api/accounts")
    @PreAuthorize(READERS)
    public List<Map<String, Object>> list(@RequestParam(required = false) UUID customer, @RequestParam(required = false) String q) {
        return accounts.list(customer, q);
    }

    @GetMapping("/api/accounts/{id}")
    @PreAuthorize(READERS)
    public Map<String, Object> get(@PathVariable UUID id) {
        return accounts.get(id);
    }

    @GetMapping("/api/accounts/{id}/statement")
    @PreAuthorize(READERS)
    public Map<String, Object> statement(@PathVariable UUID id, @RequestParam(required = false) LocalDate from,
                                         @RequestParam(required = false) LocalDate to) {
        return accounts.statement(id, from, to);
    }

    @PostMapping("/api/accounts")
    @PreAuthorize(SERVICE)
    @ResponseStatus(HttpStatus.CREATED)
    public Map<String, Object> open(@RequestBody AccountService.OpenIn in) {
        return accounts.open(in, CurrentStaff.get());
    }

    @PostMapping("/api/transfers")
    @PreAuthorize(MOVERS)
    @ResponseStatus(HttpStatus.CREATED)
    public Map<String, Object> transfer(@RequestBody AccountService.TransferIn in) {
        return accounts.transfer(in, CurrentStaff.get());
    }

    public record HoldIn(BigDecimal amount, String reason, LocalDate untilDate) {}

    @PostMapping("/api/accounts/{id}/holds")
    @PreAuthorize("hasAnyRole('CUSTOMER_SERVICE', 'BRANCH_MANAGER', 'COMPLIANCE')")
    @ResponseStatus(HttpStatus.CREATED)
    public Map<String, Object> hold(@PathVariable UUID id, @RequestBody HoldIn in) {
        return accounts.hold(id, in.amount(), in.reason(), in.untilDate(), CurrentStaff.get());
    }

    @PostMapping("/api/holds/{id}/release")
    @PreAuthorize("hasAnyRole('CUSTOMER_SERVICE', 'BRANCH_MANAGER', 'COMPLIANCE')")
    @ResponseStatus(HttpStatus.CREATED)
    public Map<String, Object> release(@PathVariable UUID id) {
        return Map.of("approval_id", accounts.releaseHold(id, CurrentStaff.get()));
    }

    public record ReasonIn(String restriction, String reason, UUID transferTo) {}

    @PostMapping("/api/accounts/{id}/restriction")
    @PreAuthorize("hasAnyRole('CUSTOMER_SERVICE', 'BRANCH_MANAGER', 'COMPLIANCE')")
    @ResponseStatus(HttpStatus.CREATED)
    public Map<String, Object> restrict(@PathVariable UUID id, @RequestBody ReasonIn in) {
        return Map.of("approval_id", accounts.restrict(id, in.restriction(), in.reason(), CurrentStaff.get()));
    }

    @PostMapping("/api/accounts/{id}/reactivate")
    @PreAuthorize(SERVICE)
    @ResponseStatus(HttpStatus.CREATED)
    public Map<String, Object> reactivate(@PathVariable UUID id, @RequestBody(required = false) ReasonIn in) {
        return Map.of("approval_id", accounts.reactivate(id, in == null ? null : in.reason(), CurrentStaff.get()));
    }

    @PostMapping("/api/accounts/{id}/close")
    @PreAuthorize(SERVICE)
    @ResponseStatus(HttpStatus.CREATED)
    public Map<String, Object> close(@PathVariable UUID id, @RequestBody(required = false) ReasonIn in) {
        return Map.of("approval_id", accounts.close(id, in == null ? null : in.transferTo(), in == null ? null : in.reason(), CurrentStaff.get()));
    }

    @PostMapping("/api/account-entries/{ref}/reverse")
    @PreAuthorize(SERVICE)
    @ResponseStatus(HttpStatus.CREATED)
    public Map<String, Object> reverse(@PathVariable String ref, @RequestBody ReasonIn in) {
        return Map.of("approval_id", accounts.requestReversal(ref, in.reason(), CurrentStaff.get()));
    }
}
