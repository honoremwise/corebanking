package rw.corebanking.approval;

import com.fasterxml.jackson.databind.JsonNode;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.annotation.Bean;
import org.springframework.http.HttpStatus;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import rw.corebanking.security.CurrentStaff;
import rw.corebanking.security.Role;
import rw.corebanking.security.StaffPrincipal;

/** Approval routes: listed for administrators and auditors; set by one administrator, approved by another. */
@RestController
public class RouteController {

    private final ApprovalRoutes routes;
    private final ApprovalService approvals;

    public RouteController(ApprovalRoutes routes, ApprovalService approvals) {
        this.routes = routes;
        this.approvals = approvals;
    }

    @GetMapping("/api/approval-routes")
    @PreAuthorize("hasAnyAuthority('approval.routes.manage', 'audit.view')")
    public List<Map<String, Object>> list() {
        return routes.list();
    }

    @GetMapping("/api/approval-routes/kinds")
    @PreAuthorize("hasAnyAuthority('approval.routes.manage', 'audit.view')")
    public Set<String> kinds() {
        return routes.kinds();
    }

    @PostMapping("/api/approval-routes")
    @PreAuthorize("hasAuthority('approval.routes.manage')")
    @ResponseStatus(HttpStatus.CREATED)
    public Map<String, Object> save(@RequestBody ApprovalRoutes.RouteIn in) {
        Map<String, Object> p = routes.check(in);
        return Map.of("approval_id", approvals.create(ApprovalRoutes.KIND, routes.summary(p), p, CurrentStaff.get()));
    }

    @Bean
    public static ApprovalHandler approvalRouteApproval(ObjectProvider<ApprovalRoutes> s) {
        return new ApprovalHandler() {
            @Override
            public String kind() {
                return ApprovalRoutes.KIND;
            }

            @Override
            public Role checkerRole() {
                return Role.ADMIN;
            }

            @Override
            public String apply(JsonNode payload, UUID makerId, StaffPrincipal checker) {
                return s.getObject().apply(payload, makerId);
            }
        };
    }

}
