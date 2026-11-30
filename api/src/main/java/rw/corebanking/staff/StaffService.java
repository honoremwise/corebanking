package rw.corebanking.staff;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import rw.corebanking.audit.AuditService;
import rw.corebanking.auth.PasswordResets;
import rw.corebanking.config.CoreProperties;
import rw.corebanking.common.ApiException;
import rw.corebanking.security.StaffPrincipal;

/**
 * Staff accounts. A new person gets a welcome email with a link to choose their own password (an administrator never
 * knows it), then registers an authenticator app at their first sign-in. A forgotten password: an administrator sends
 * a reset link. Changing roles, deactivating or resetting signs them out. (The command line's create-admin, for the
 * very first administrator, still takes a typed password: whoever runs it has the server.)
 */
@Service
public class StaffService {

    private final StaffRepository staff;
    private final PasswordEncoder encoder;
    private final AuditService audit;
    private final NamedParameterJdbcTemplate jdbc;
    private final PasswordResets links;
    private final CoreProperties props;
    private final rw.corebanking.role.PermissionCatalog catalog;
    private static final java.security.SecureRandom RANDOM = new java.security.SecureRandom();

    public StaffService(StaffRepository staff, PasswordEncoder encoder, AuditService audit, NamedParameterJdbcTemplate jdbc,
                        PasswordResets links, CoreProperties props, rw.corebanking.role.PermissionCatalog catalog) {
        this.catalog = catalog;
        this.staff = staff;
        this.encoder = encoder;
        this.audit = audit;
        this.jdbc = jdbc;
        this.links = links;
        this.props = props;
    }

    /** A new member of staff, who chooses their own password from the welcome email. */
    @Transactional
    public Staff invite(String username, String fullName, String email, UUID branchId, Set<String> roles, String createdBy) {
        if (blank(email) == null) {
            throw ApiException.invalid("email_required", "email");
        }
        byte[] raw = new byte[32];
        RANDOM.nextBytes(raw);
        String nobodyKnows = java.util.Base64.getEncoder().encodeToString(raw);  // replaced from the welcome link
        Staff s = create(username, fullName, email, branchId, roles, nobodyKnows, true, createdBy);
        links.send(s, PasswordResets.Purpose.WELCOME);
        return s;
    }

    /** A forgotten password: a link to choose a new one, by email. Never for one's own account. */
    @Transactional
    public Staff sendPasswordLink(StaffPrincipal by, UUID id) {
        Staff s = staff.byId(id).orElseThrow(ApiException::notFound);
        if (by.id().equals(id)) {
            throw ApiException.conflict("own_account");
        }
        links.send(s, PasswordResets.Purpose.ADMIN_RESET);
        return s;
    }

    /** With CORE_STAFF_EMAIL_DOMAIN=bank.rw, only addresses at bank.rw (the bank's own mailboxes). */
    public static void checkEmailDomain(String email, String domain) {
        if (email == null || domain == null || domain.isBlank()) {
            return;
        }
        if (!email.trim().toLowerCase(java.util.Locale.ROOT).endsWith("@" + domain.trim().toLowerCase(java.util.Locale.ROOT))) {
            throw ApiException.invalid("email_domain", "email");
        }
    }

    @Transactional
    public Staff create(String username, String fullName, String email, UUID branchId, Set<String> roles,
                        String password, boolean mustChange, String createdBy) {
        String name = username.trim().toLowerCase();
        if (!name.matches("^[a-z0-9._-]{3,40}$")) {
            throw ApiException.invalid("invalid_username", "username");
        }
        PasswordPolicy.check(password, name, "one_time_password");
        checkEmailDomain(blank(email), props.staffEmailDomain());
        checkRoles(roles);
        checkBranch(branchId);
        UUID id = UUID.randomUUID();
        try {
            staff.insert(id, name, fullName.trim(), blank(email), branchId, encoder.encode(password), mustChange,
                    new java.util.TreeSet<>(roles), createdBy);
        } catch (DuplicateKeyException e) {
            throw new ApiException(org.springframework.http.HttpStatus.CONFLICT, "already_exists", "username");
        }
        Map<String, Object> details = new LinkedHashMap<>();
        details.put("username", name);
        details.put("roles", roles);
        details.put("branch_id", branchId);
        audit.record("staff.created", "staff", id, details);
        return staff.byId(id).orElseThrow();
    }

    @Transactional
    public Staff update(StaffPrincipal by, UUID id, String fullName, String email, UUID branchId, Set<String> roles) {
        Staff s = staff.byId(id).orElseThrow(ApiException::notFound);
        Set<String> wanted = new java.util.TreeSet<>(roles);
        boolean rolesChanged = !wanted.equals(s.roles());
        if (rolesChanged && by.id().equals(id)) {
            throw ApiException.conflict("own_roles");  // another administrator changes an administrator's access
        }
        checkRoles(wanted);
        checkEmailDomain(blank(email), props.staffEmailDomain());
        checkBranch(branchId);
        staff.update(id, "full_name = :name, email = :email, branch_id = :branch"
                        + (rolesChanged ? ", session_version = session_version + 1" : ""),
                new MapSqlParameterSource().addValue("name", fullName.trim()).addValue("email", blank(email)).addValue("branch", branchId));
        if (rolesChanged) {
            staff.setRoles(id, wanted);
        }
        Map<String, Object> details = new LinkedHashMap<>();
        details.put("roles_before", s.roles());
        if (!java.util.Objects.equals(s.email(), blank(email))) {
            details.put("email_before", s.email());
            details.put("email_after", blank(email));
        }
        details.put("roles_after", wanted);
        details.put("branch_id", branchId);
        audit.record("staff.updated", "staff", id, details);
        return staff.byId(id).orElseThrow();
    }

    @Transactional
    public Staff setActive(StaffPrincipal by, UUID id, boolean active) {
        Staff s = staff.byId(id).orElseThrow(ApiException::notFound);
        if (!active && by.id().equals(id)) {
            throw ApiException.conflict("own_account");
        }
        staff.update(id, "active = :active, session_version = session_version + 1", new MapSqlParameterSource().addValue("active", active));
        audit.record(active ? "staff.activated" : "staff.deactivated", "staff", id, Map.of("username", s.username()));
        return staff.byId(id).orElseThrow();
    }

    @Transactional
    public Staff unlock(UUID id) {
        Staff s = staff.byId(id).orElseThrow(ApiException::notFound);
        staff.update(id, "failed_logins = 0, locked_until = NULL", new MapSqlParameterSource());
        audit.record("staff.unlocked", "staff", id, Map.of("username", s.username()));
        return staff.byId(id).orElseThrow();
    }

    /** A lost phone: they register a new authenticator at their next sign-in. */
    @Transactional
    public Staff resetMfa(StaffPrincipal by, UUID id) {
        Staff s = staff.byId(id).orElseThrow(ApiException::notFound);
        if (by.id().equals(id)) {
            throw ApiException.conflict("own_account");
        }
        staff.update(id, "mfa_secret = NULL, mfa_enabled = false, session_version = session_version + 1", new MapSqlParameterSource());
        audit.record("staff.mfa_reset", "staff", id, Map.of("username", s.username()));
        return staff.byId(id).orElseThrow();
    }

    /**
     * Roles must exist and be switched on, and together keep duties apart: whoever manages access never also moves or
     * approves money, and whoever reads the audit log never does either (see {@link rw.corebanking.role.PermissionCatalog}).
     */
    void checkRoles(Set<String> roles) {
        if (!roles.isEmpty()) {
            Integer known = jdbc.queryForObject("SELECT count(*) FROM roles WHERE active AND code IN (:r)", Map.of("r", roles), Integer.class);
            if (known == null || known != roles.size()) {
                throw ApiException.invalid("unknown_role", "roles");
            }
        }
        catalog.checkSeparation(catalog.permissionsOf(roles), "roles");
    }

    private void checkBranch(UUID branchId) {
        if (branchId != null) {
            Integer found = jdbc.queryForObject("SELECT count(*) FROM branches WHERE id = :id AND active", Map.of("id", branchId), Integer.class);
            if (found == null || found == 0) {
                throw ApiException.invalid("unknown_branch", "branch_id");
            }
        }
    }

    private static String blank(String value) {
        return value == null || value.isBlank() ? null : value.trim();
    }
}
