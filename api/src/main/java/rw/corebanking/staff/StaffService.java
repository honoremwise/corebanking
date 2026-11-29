package rw.corebanking.staff;

import java.util.EnumSet;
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
import rw.corebanking.common.ApiException;
import rw.corebanking.security.Role;
import rw.corebanking.security.StaffPrincipal;

/**
 * Staff accounts. An administrator gives a new person a one-time password, which they must change when they first
 * sign in, then they register an authenticator app. Changing roles, deactivating or resetting signs them out.
 */
@Service
public class StaffService {

    private final StaffRepository staff;
    private final PasswordEncoder encoder;
    private final AuditService audit;
    private final NamedParameterJdbcTemplate jdbc;

    public StaffService(StaffRepository staff, PasswordEncoder encoder, AuditService audit, NamedParameterJdbcTemplate jdbc) {
        this.staff = staff;
        this.encoder = encoder;
        this.audit = audit;
        this.jdbc = jdbc;
    }

    @Transactional
    public Staff create(String username, String fullName, String email, UUID branchId, Set<Role> roles,
                        String password, boolean mustChange, String createdBy) {
        String name = username.trim().toLowerCase();
        if (!name.matches("^[a-z0-9._-]{3,40}$")) {
            throw ApiException.invalid("invalid_username", "username");
        }
        PasswordPolicy.check(password, name, "one_time_password");
        checkRoles(roles);
        checkBranch(branchId);
        UUID id = UUID.randomUUID();
        try {
            staff.insert(id, name, fullName.trim(), blank(email), branchId, encoder.encode(password), mustChange,
                    roles.isEmpty() ? EnumSet.noneOf(Role.class) : EnumSet.copyOf(roles), createdBy);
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
    public Staff update(StaffPrincipal by, UUID id, String fullName, String email, UUID branchId, Set<Role> roles) {
        Staff s = staff.byId(id).orElseThrow(ApiException::notFound);
        Set<Role> wanted = roles.isEmpty() ? EnumSet.noneOf(Role.class) : EnumSet.copyOf(roles);
        boolean rolesChanged = !wanted.equals(s.roles());
        if (rolesChanged && by.id().equals(id)) {
            throw ApiException.conflict("own_roles");  // another administrator changes an administrator's access
        }
        checkRoles(wanted);
        checkBranch(branchId);
        staff.update(id, "full_name = :name, email = :email, branch_id = :branch"
                        + (rolesChanged ? ", session_version = session_version + 1" : ""),
                new MapSqlParameterSource().addValue("name", fullName.trim()).addValue("email", blank(email)).addValue("branch", branchId));
        if (rolesChanged) {
            staff.setRoles(id, wanted);
        }
        Map<String, Object> details = new LinkedHashMap<>();
        details.put("roles_before", s.roles());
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

    /** A forgotten password: a new one-time password, changed at the next sign-in. */
    @Transactional
    public Staff resetPassword(StaffPrincipal by, UUID id, String oneTimePassword) {
        Staff s = staff.byId(id).orElseThrow(ApiException::notFound);
        if (by.id().equals(id)) {
            throw ApiException.conflict("own_account");
        }
        PasswordPolicy.check(oneTimePassword, s.username(), "one_time_password");
        staff.update(id, "password_hash = :hash, must_change_password = true, failed_logins = 0, locked_until = NULL, "
                + "session_version = session_version + 1", new MapSqlParameterSource().addValue("hash", encoder.encode(oneTimePassword)));
        audit.record("staff.password_reset", "staff", id, Map.of("username", s.username()));
        return staff.byId(id).orElseThrow();
    }

    /**
     * Separation of duties: whoever manages access (ADMIN) or checks everyone's work (AUDITOR) holds no other role, so
     * an administrator never also moves money and an auditor never audits their own work.
     */
    static void checkRoles(Set<Role> roles) {
        for (Role alone : EnumSet.of(Role.ADMIN, Role.AUDITOR)) {
            if (roles.contains(alone) && roles.size() > 1) {
                throw ApiException.invalid("role_conflict", "roles");
            }
        }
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
