package rw.corebanking.role;

import com.fasterxml.jackson.databind.JsonNode;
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
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import rw.corebanking.approval.ApprovalHandler;
import rw.corebanking.security.CurrentStaff;
import rw.corebanking.security.Role;
import rw.corebanking.security.StaffPrincipal;

@RestController
public class RoleController {

    private final RoleService roles;

    public RoleController(RoleService roles) {
        this.roles = roles;
    }

    @GetMapping("/api/roles")
    @PreAuthorize("hasAnyAuthority('role.manage', 'staff.manage', 'audit.view')")
    public List<Map<String, Object>> roles() {
        return roles.roles();
    }

    @GetMapping("/api/permissions")
    @PreAuthorize("hasAnyAuthority('role.manage', 'staff.manage', 'audit.view')")
    public List<Map<String, Object>> permissions() {
        return roles.permissions();
    }

    @PostMapping("/api/roles")
    @PreAuthorize("hasAuthority('role.manage')")
    @ResponseStatus(HttpStatus.CREATED)
    public Map<String, Object> create(@RequestBody RoleService.RoleIn in) {
        return Map.of("approval_id", roles.request(in, true, CurrentStaff.get()));
    }

    @PutMapping("/api/roles/{code}")
    @PreAuthorize("hasAuthority('role.manage')")
    @ResponseStatus(HttpStatus.CREATED)
    public Map<String, Object> change(@PathVariable String code, @RequestBody RoleService.RoleIn in) {
        return Map.of("approval_id", roles.request(new RoleService.RoleIn(code, in.name(), in.description(), in.permissions(), in.active()),
                false, CurrentStaff.get()));
    }

    @Bean
    public static ApprovalHandler roleChangeApproval(ObjectProvider<RoleService> s) {
        return new ApprovalHandler() {
            @Override
            public String kind() {
                return RoleService.KIND;
            }

            @Override
            public Role checkerRole() {
                return Role.ADMIN;
            }

            @Override
            public String apply(JsonNode payload, UUID makerId, StaffPrincipal checker) {
                return s.getObject().apply(payload);
            }
        };
    }
}
