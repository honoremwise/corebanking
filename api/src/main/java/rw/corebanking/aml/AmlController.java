package rw.corebanking.aml;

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
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import rw.corebanking.approval.ApprovalHandler;
import rw.corebanking.calendar.BusinessDateService;
import rw.corebanking.calendar.EndOfDayJob;
import rw.corebanking.security.CurrentStaff;
import rw.corebanking.security.Role;
import rw.corebanking.security.StaffPrincipal;

@RestController
public class AmlController {

    private final AmlService aml;
    private final BusinessDateService days;
    private final Watchlist watchlist;

    public AmlController(AmlService aml, BusinessDateService days, Watchlist watchlist) {
        this.aml = aml;
        this.days = days;
        this.watchlist = watchlist;
    }

    public record ReasonIn(String reason) {}

    @GetMapping("/api/watchlist")
    @PreAuthorize("hasAuthority('aml.view')")
    public List<Map<String, Object>> watchlist(@RequestParam(required = false) String q) {
        return watchlist.entries(q);
    }

    @GetMapping("/api/watchlist/matches")
    @PreAuthorize("hasAuthority('aml.view')")
    public List<Map<String, Object>> watchlistMatches() {
        return watchlist.hits();
    }

    @PostMapping("/api/watchlist")
    @PreAuthorize("hasAuthority('watchlist.manage')")
    @ResponseStatus(HttpStatus.CREATED)
    public Map<String, Object> addToWatchlist(@RequestBody Watchlist.EntryIn in) {
        return watchlist.add(in, CurrentStaff.get());
    }

    @PostMapping("/api/watchlist/import")
    @PreAuthorize("hasAuthority('watchlist.manage')")
    @ResponseStatus(HttpStatus.CREATED)
    public Map<String, Object> importWatchlist(@RequestBody Watchlist.ImportIn in) {
        return watchlist.importList(in, CurrentStaff.get());
    }

    @PostMapping("/api/watchlist/{id}/remove")
    @PreAuthorize("hasAuthority('watchlist.manage')")
    @ResponseStatus(HttpStatus.CREATED)
    public Map<String, Object> removeFromWatchlist(@PathVariable UUID id, @RequestBody ReasonIn in) {
        return Map.of("approval_id", watchlist.requestRemove(id, in.reason(), CurrentStaff.get()));
    }

    @PostMapping("/api/watchlist/screen")
    @PreAuthorize("hasAuthority('watchlist.manage')")
    public Map<String, Object> screenNow() {
        return Map.of("matches", watchlist.screenAll());
    }

    @Bean
    public static ApprovalHandler watchlistRemoveApproval(ObjectProvider<Watchlist> s) {
        return new ApprovalHandler() {
            @Override
            public String kind() {
                return Watchlist.REMOVE_KIND;
            }

            @Override
            public Role checkerRole() {
                return Role.COMPLIANCE;
            }

            @Override
            public String apply(JsonNode payload, UUID makerId, StaffPrincipal checker) {
                return s.getObject().approveRemove(payload);
            }
        };
    }

    /** Every night: all customers against the whole watch list (names and owners change; entries are added). */
    @Bean
    public static EndOfDayJob watchlistScreeningJob(ObjectProvider<Watchlist> s) {
        return new EndOfDayJob() {
            @Override
            public String name() {
                return "Watch list screening";
            }

            @Override
            public int order() {
                return 96;
            }

            @Override
            public String run(LocalDate closing, LocalDate next) {
                return s.getObject().screenAll(closing) + " new watch list matches";
            }
        };
    }

    @GetMapping("/api/aml/rules")
    @PreAuthorize("hasAuthority('aml.view')")
    public List<Map<String, Object>> rules() {
        return aml.rules();
    }

    @PutMapping("/api/aml/rules")
    @PreAuthorize("hasAuthority('aml.rules.change')")
    @ResponseStatus(HttpStatus.CREATED)
    public Map<String, Object> requestRules(@RequestBody List<AmlService.RuleIn> in) {
        return Map.of("approval_id", aml.requestRules(in, CurrentStaff.get()));
    }

    @GetMapping("/api/aml/alerts")
    @PreAuthorize("hasAuthority('aml.view')")
    public List<Map<String, Object>> alerts(@RequestParam(required = false) String status, @RequestParam(required = false) UUID customer) {
        return aml.alerts(status, customer);
    }

    @PostMapping("/api/aml/alerts/{id}/decide")
    @PreAuthorize("hasAuthority('aml.decide')")
    public Map<String, Object> decide(@PathVariable UUID id, @RequestBody AmlService.DecisionIn in) {
        aml.decide(id, in, CurrentStaff.get());
        return Map.of("decided", true);
    }

    @GetMapping("/api/aml/cash-report")
    @PreAuthorize("hasAuthority('aml.view')")
    public Map<String, Object> cashReport(@RequestParam(required = false) LocalDate from, @RequestParam(required = false) LocalDate to) {
        LocalDate t = to == null ? days.current().date() : to;
        return aml.cashReport(from == null ? t.withDayOfMonth(1) : from, t);
    }

    @GetMapping("/api/kyc/reviews")
    @PreAuthorize("hasAuthority('kyc.queue.view')")
    public List<Map<String, Object>> queue(@RequestParam(required = false) Integer within) {
        return aml.reviewQueue(within == null ? 30 : Math.max(0, Math.min(within, 365)));
    }

    @GetMapping("/api/customers/{id}/kyc-reviews")
    @PreAuthorize("hasAuthority('kyc.queue.view')")
    public List<Map<String, Object>> reviews(@PathVariable UUID id) {
        return aml.reviews(id);
    }

    @PostMapping("/api/customers/{id}/kyc-review")
    @PreAuthorize("hasAuthority('kyc.review')")
    public Map<String, Object> review(@PathVariable UUID id, @RequestBody AmlService.ReviewIn in) {
        return aml.review(id, in, CurrentStaff.get());
    }

    @Bean
    public static ApprovalHandler amlRulesApproval(ObjectProvider<AmlService> s) {
        return new ApprovalHandler() {
            @Override
            public String kind() {
                return AmlService.RULES_KIND;
            }

            @Override
            public Role checkerRole() {
                return Role.COMPLIANCE;
            }

            @Override
            public String apply(JsonNode payload, UUID makerId, StaffPrincipal checker) {
                return s.getObject().approveRules(payload);
            }
        };
    }

    /** After every posting of the day: the day's entries screened against the AML rules. */
    @Bean
    public static EndOfDayJob amlScreeningJob(ObjectProvider<AmlService> s) {
        return new EndOfDayJob() {
            @Override
            public String name() {
                return "AML screening";
            }

            @Override
            public int order() {
                return 95;
            }

            @Override
            public String run(LocalDate closing, LocalDate next) {
                return s.getObject().screen(closing) + " alerts raised";
            }
        };
    }
}
