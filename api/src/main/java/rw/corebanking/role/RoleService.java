package rw.corebanking.role;

import com.fasterxml.jackson.databind.JsonNode;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import rw.corebanking.approval.ApprovalService;
import rw.corebanking.audit.AuditService;
import rw.corebanking.common.ApiException;
import rw.corebanking.security.Permission.Def;
import rw.corebanking.security.StaffPrincipal;

/**
 * Roles: create one, change its name or permissions, or switch it off. An administrator asks; a second administrator
 * approves. People holding the role are signed out when it changes, so their next sign-in has the new permissions.
 * The administrator role cannot lose what it needs to manage staff and roles, and cannot be switched off.
 */
@Service
public class RoleService {

    public static final String KIND = "ROLE_CHANGE";
    static final Set<String> ADMIN_KEEPS = Set.of("staff.manage", "role.manage", "approve." + KIND);

    private final NamedParameterJdbcTemplate jdbc;
    private final ApprovalService approvals;
    private final AuditService audit;
    private final PermissionCatalog catalog;

    public RoleService(NamedParameterJdbcTemplate jdbc, ApprovalService approvals, AuditService audit, PermissionCatalog catalog) {
        this.jdbc = jdbc;
        this.approvals = approvals;
        this.audit = audit;
        this.catalog = catalog;
    }

    public List<Map<String, Object>> roles() {
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map<String, Object> r : jdbc.queryForList("""
                SELECT r.code, r.name, r.description, r.built_in, r.active,
                       (SELECT count(*) FROM staff_roles s JOIN staff t ON t.id = s.staff_id WHERE s.role = r.code AND t.active) AS staff
                FROM roles r ORDER BY r.built_in DESC, r.name
                """, Map.of())) {
            Map<String, Object> x = new LinkedHashMap<>(r);
            x.put("permissions", new TreeSet<>(jdbc.queryForList("SELECT permission FROM role_permissions WHERE role_code = :c",
                    Map.of("c", r.get("code")), String.class)));
            out.add(x);
        }
        return out;
    }

    public List<Map<String, Object>> permissions() {
        List<Map<String, Object>> out = new ArrayList<>();
        for (Def d : catalog.all()) {
            out.add(Map.of("code", d.code(), "group", d.group(), "label", d.label(), "kind", d.kind().name()));
        }
        return out;
    }

    public record RoleIn(String code, String name, String description, List<String> permissions, Boolean active) {}

    @Transactional
    public UUID request(RoleIn in, boolean creating, StaffPrincipal maker) {
        String code = in.code() == null ? "" : in.code().trim().toUpperCase(Locale.ROOT).replace(' ', '_').replace('-', '_');
        if (!code.matches("[A-Z][A-Z0-9_]{1,39}")) {
            throw ApiException.invalid("invalid_role_code", "code");
        }
        List<Map<String, Object>> existing = jdbc.queryForList("SELECT * FROM roles WHERE code = :c", Map.of("c", code));
        if (creating && !existing.isEmpty()) {
            throw ApiException.invalid("duplicate", "code");
        }
        if (!creating && existing.isEmpty()) {
            throw ApiException.notFound();
        }
        String name = in.name() == null ? "" : in.name().trim();
        if (name.isEmpty() || name.length() > 80) {
            throw ApiException.invalid("required", "name");
        }
        String description = in.description() == null || in.description().isBlank() ? null : in.description().trim();
        if (description != null && description.length() > 300) {
            throw ApiException.invalid("too_long", "description");
        }
        Set<String> perms = new TreeSet<>(in.permissions() == null ? List.of() : in.permissions());
        for (String p : perms) {
            if (!catalog.exists(p)) {
                throw ApiException.invalid("unknown_permission", "permissions");
            }
        }
        boolean active = in.active() == null || in.active();
        if (code.equals("ADMIN") && (!active || !perms.containsAll(ADMIN_KEEPS))) {
            throw ApiException.invalid("admin_role_needs", "permissions");
        }
        catalog.checkSeparation(perms, "permissions");
        checkHolders(code, perms, active);
        Map<String, Object> p = new LinkedHashMap<>();
        p.put("code", code);
        p.put("name", name);
        p.put("description", description);
        p.put("permissions", new ArrayList<>(perms));
        p.put("active", active);
        p.put("creating", creating);
        String summary;
        if (creating) {
            summary = "New role " + code + " (" + name + ") with " + perms.size() + " permissions";
        } else {
            Set<String> before = new TreeSet<>(jdbc.queryForList("SELECT permission FROM role_permissions WHERE role_code = :c", Map.of("c", code), String.class));
            Set<String> added = new TreeSet<>(perms);
            added.removeAll(before);
            Set<String> removed = new TreeSet<>(before);
            removed.removeAll(perms);
            p.put("added", new ArrayList<>(added));
            p.put("removed", new ArrayList<>(removed));
            summary = "Change role " + code + (active ? "" : " (switch off)") + ": +" + added.size() + " / -" + removed.size() + " permissions"
                    + (added.isEmpty() ? "" : "; adds " + String.join(", ", added)) + (removed.isEmpty() ? "" : "; removes " + String.join(", ", removed));
        }
        return approvals.create(KIND, summary.length() > 300 ? summary.substring(0, 297) + "..." : summary, p, maker);
    }

    /** Everyone holding the role must still keep their duties apart once it changes. */
    private void checkHolders(String code, Set<String> perms, boolean active) {
        for (UUID staff : jdbc.queryForList("SELECT staff_id FROM staff_roles WHERE role = :c", Map.of("c", code), UUID.class)) {
            List<String> others = jdbc.queryForList("SELECT role FROM staff_roles WHERE staff_id = :s AND role <> :c",
                    Map.of("s", staff, "c", code), String.class);
            List<String> all = catalog.permissionsOf(others);
            if (active) {
                all.addAll(perms);
            }
            try {
                catalog.checkSeparation(all, "permissions");
            } catch (ApiException e) {
                throw ApiException.invalid("role_conflict_for_holders", "permissions");
            }
        }
    }

    @Transactional
    public String apply(JsonNode p) {
        String code = p.get("code").asText();
        boolean creating = p.get("creating").asBoolean();
        boolean exists = !jdbc.queryForList("SELECT code FROM roles WHERE code = :c", Map.of("c", code)).isEmpty();
        if (creating && exists) {
            throw ApiException.conflict("duplicate_role");
        }
        List<String> perms = new ArrayList<>();
        p.get("permissions").forEach(x -> perms.add(x.asText()));
        checkHolders(code, Set.copyOf(perms), p.get("active").asBoolean());
        MapSqlParameterSource q = new MapSqlParameterSource().addValue("c", code).addValue("n", p.get("name").asText())
                .addValue("d", p.get("description").isNull() ? null : p.get("description").asText()).addValue("a", p.get("active").asBoolean());
        if (exists) {
            jdbc.update("UPDATE roles SET name = :n, description = :d, active = :a WHERE code = :c", q);
        } else {
            jdbc.update("INSERT INTO roles (code, name, description, active) VALUES (:c, :n, :d, :a)", q);
        }
        jdbc.update("DELETE FROM role_permissions WHERE role_code = :c", Map.of("c", code));
        for (String perm : perms) {
            jdbc.update("INSERT INTO role_permissions (role_code, permission) VALUES (:c, :p)", Map.of("c", code, "p", perm));
        }
        // Holders sign in again, and get the new permissions.
        jdbc.update("UPDATE staff SET session_version = session_version + 1 WHERE id IN (SELECT staff_id FROM staff_roles WHERE role = :c)",
                Map.of("c", code));
        Map<String, Object> details = new LinkedHashMap<>();
        details.put("permissions", perms);
        details.put("active", p.get("active").asBoolean());
        audit.record(creating ? "role.created" : "role.changed", "role", code, details);
        return code;
    }
}
