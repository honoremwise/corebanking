package rw.corebanking.role;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;
import rw.corebanking.approval.ApprovalHandler;
import rw.corebanking.common.ApiException;
import rw.corebanking.security.Permission;
import rw.corebanking.security.Permission.Def;
import rw.corebanking.security.Permission.Kind;
import rw.corebanking.security.Role;

/**
 * Every permission there is: the fixed ones, and one per approval kind. When the application starts, a permission
 * that has never been seen is given to its built-in roles once (that is how new modules arrive with sensible access);
 * after that, only administrators change who has it.
 */
@Component
public class PermissionCatalog {

    /** Approval kinds that change who may do what: approving them is an administrator's duty. */
    static final Set<String> ADMIN_APPROVALS = Set.of(RoleService.KIND, rw.corebanking.approval.ApprovalRoutes.KIND);

    private final NamedParameterJdbcTemplate jdbc;
    private final Map<String, Def> all = new LinkedHashMap<>();

    public PermissionCatalog(NamedParameterJdbcTemplate jdbc, List<ApprovalHandler> handlers) {
        this.jdbc = jdbc;
        for (Def d : Permission.ALL) {
            all.put(d.code(), d);
        }
        handlers.stream().sorted(Comparator.comparing(ApprovalHandler::kind)).forEach(h -> {
            String label = "Approve: " + h.kind().toLowerCase().replace('_', ' ');
            Kind kind = ADMIN_APPROVALS.contains(h.kind()) ? Kind.ADMIN : Kind.APPROVE;
            all.put(h.permission(), new Def(h.permission(), "Approvals", label, kind, Set.of(h.checkerRole())));
        });
    }

    public Collection<Def> all() {
        return all.values();
    }

    public Def get(String code) {
        return all.get(code);
    }

    public boolean exists(String code) {
        return all.containsKey(code);
    }

    @EventListener(ApplicationReadyEvent.class)
    @Transactional
    public void seed() {
        Set<String> seen = Set.copyOf(jdbc.queryForList("SELECT permission FROM permission_seeds", Map.of(), String.class));
        for (Def d : all.values()) {
            if (seen.contains(d.code())) {
                continue;
            }
            for (Role r : d.defaults()) {
                jdbc.update("""
                        INSERT INTO role_permissions (role_code, permission) SELECT :r, :p WHERE EXISTS (SELECT 1 FROM roles WHERE code = :r)
                        ON CONFLICT DO NOTHING
                        """, new MapSqlParameterSource().addValue("r", r.name()).addValue("p", d.code()));
            }
            jdbc.update("INSERT INTO permission_seeds (permission) VALUES (:p) ON CONFLICT DO NOTHING", Map.of("p", d.code()));
        }
    }

    /**
     * Duties kept apart, for one role or everything a person's roles give: administration (staff, roles, branches)
     * with nothing that changes or approves business data; and whoever reads the audit log changes nothing either,
     * unless they are an administrator.
     */
    public void checkSeparation(Collection<String> permissions, String field) {
        boolean admin = false;
        boolean business = false;
        for (String p : permissions) {
            Def d = all.get(p);
            if (d == null) {
                continue;
            }
            admin |= d.kind() == Kind.ADMIN;
            business |= d.kind() == Kind.ACT || d.kind() == Kind.APPROVE;
        }
        if (admin && business) {
            throw ApiException.invalid("role_conflict", field);
        }
        if (permissions.contains("audit.view") && business) {
            throw ApiException.invalid("role_conflict", field);
        }
    }

    /** The permissions of these roles (active ones), together. */
    public List<String> permissionsOf(Collection<String> roles) {
        if (roles.isEmpty()) {
            return new ArrayList<>();
        }
        return jdbc.queryForList("""
                SELECT DISTINCT p.permission FROM role_permissions p JOIN roles r ON r.code = p.role_code WHERE r.active AND r.code IN (:r)
                """, Map.of("r", roles), String.class);
    }
}
