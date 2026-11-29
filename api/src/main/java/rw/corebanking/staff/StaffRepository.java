package rw.corebanking.staff;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;
import rw.corebanking.security.Role;

@Repository
public class StaffRepository {

    private final NamedParameterJdbcTemplate jdbc;

    public StaffRepository(NamedParameterJdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public Optional<Staff> byUsername(String username) {
        return one("WHERE username = :v", username.trim().toLowerCase());
    }

    public Optional<Staff> byId(UUID id) {
        return one("WHERE id = :v", id);
    }

    public List<Staff> all() {
        List<Staff> rows = jdbc.query("SELECT * FROM staff ORDER BY full_name", Map.of(), (rs, i) -> row(rs, EnumSet.noneOf(Role.class)));
        Map<UUID, Set<Role>> roles = new HashMap<>();
        jdbc.query("SELECT staff_id, role FROM staff_roles", rs -> {
            roles.computeIfAbsent(rs.getObject("staff_id", UUID.class), k -> EnumSet.noneOf(Role.class)).add(Role.valueOf(rs.getString("role")));
        });
        return rows.stream().map(s -> withRoles(s, roles.getOrDefault(s.id(), EnumSet.noneOf(Role.class)))).toList();
    }

    public void insert(UUID id, String username, String fullName, String email, UUID branchId, String passwordHash,
                       boolean mustChangePassword, Set<Role> roles, String createdBy) {
        jdbc.update("""
                INSERT INTO staff (id, username, full_name, email, branch_id, password_hash, must_change_password, created_by)
                VALUES (:id, :username, :fullName, :email, :branchId, :hash, :mustChange, :createdBy)
                """, new MapSqlParameterSource().addValue("id", id).addValue("username", username)
                .addValue("fullName", fullName).addValue("email", email).addValue("branchId", branchId)
                .addValue("hash", passwordHash).addValue("mustChange", mustChangePassword).addValue("createdBy", createdBy));
        setRoles(id, roles);
    }

    public void setRoles(UUID id, Set<Role> roles) {
        jdbc.update("DELETE FROM staff_roles WHERE staff_id = :id", Map.of("id", id));
        for (Role role : roles) {
            jdbc.update("INSERT INTO staff_roles (staff_id, role) VALUES (:id, :role)", Map.of("id", id, "role", role.name()));
        }
    }

    public void update(UUID id, String sqlSet, MapSqlParameterSource params) {
        jdbc.update("UPDATE staff SET " + sqlSet + " WHERE id = :id", params.addValue("id", id));
    }

    public void loginFailed(UUID id, int maxFailures, Instant lockUntil) {
        jdbc.update("""
                UPDATE staff SET failed_logins = failed_logins + 1,
                       locked_until = CASE WHEN failed_logins + 1 >= :max THEN :until ELSE locked_until END
                WHERE id = :id
                """, new MapSqlParameterSource().addValue("id", id).addValue("max", maxFailures).addValue("until", odt(lockUntil)));
    }

    /** Signed in: failures cleared, the code's time step kept so it cannot be used again. */
    public void loginSucceeded(UUID id, long totpStep, Instant at) {
        jdbc.update("""
                UPDATE staff SET failed_logins = 0, locked_until = NULL, last_totp_step = :step, last_login_at = :at
                WHERE id = :id
                """, new MapSqlParameterSource().addValue("id", id).addValue("step", totpStep).addValue("at", odt(at)));
    }

    /** Only if the version is still the one read: two sign-ins cannot use the same code at the same time. */
    public boolean useTotpStep(UUID id, long step) {
        return jdbc.update("UPDATE staff SET last_totp_step = :step WHERE id = :id AND last_totp_step < :step",
                new MapSqlParameterSource().addValue("id", id).addValue("step", step)) == 1;
    }

    public Optional<int[]> sessionState(UUID id) {
        List<int[]> rows = jdbc.query("SELECT active, session_version FROM staff WHERE id = :id", Map.of("id", id),
                (rs, i) -> new int[] {rs.getBoolean("active") ? 1 : 0, rs.getInt("session_version")});
        return rows.stream().findFirst();
    }

    public static OffsetDateTime odt(Instant instant) {
        return instant == null ? null : OffsetDateTime.ofInstant(instant, ZoneOffset.UTC);
    }

    private Optional<Staff> one(String where, Object value) {
        List<Staff> rows = jdbc.query("SELECT * FROM staff " + where, Map.of("v", value), (rs, i) -> row(rs, EnumSet.noneOf(Role.class)));
        if (rows.isEmpty()) {
            return Optional.empty();
        }
        Staff s = rows.get(0);
        Set<Role> roles = EnumSet.noneOf(Role.class);
        jdbc.query("SELECT role FROM staff_roles WHERE staff_id = :id", Map.of("id", s.id()),
                rs -> { roles.add(Role.valueOf(rs.getString("role"))); });
        return Optional.of(withRoles(s, roles));
    }

    private static Staff withRoles(Staff s, Set<Role> roles) {
        return new Staff(s.id(), s.username(), s.fullName(), s.email(), s.branchId(), s.passwordHash(), s.mustChangePassword(),
                s.mfaSecret(), s.mfaEnabled(), s.lastTotpStep(), s.active(), s.failedLogins(), s.lockedUntil(),
                s.sessionVersion(), s.lastLoginAt(), s.createdAt(), roles);
    }

    private static Staff row(ResultSet rs, Set<Role> roles) throws SQLException {
        return new Staff(rs.getObject("id", UUID.class), rs.getString("username"), rs.getString("full_name"),
                rs.getString("email"), rs.getObject("branch_id", UUID.class), rs.getString("password_hash"),
                rs.getBoolean("must_change_password"), rs.getString("mfa_secret"), rs.getBoolean("mfa_enabled"),
                rs.getLong("last_totp_step"), rs.getBoolean("active"), rs.getInt("failed_logins"),
                instant(rs, "locked_until"), rs.getInt("session_version"), instant(rs, "last_login_at"),
                instant(rs, "created_at"), roles);
    }

    private static Instant instant(ResultSet rs, String column) throws SQLException {
        OffsetDateTime value = rs.getObject(column, OffsetDateTime.class);
        return value == null ? null : value.toInstant();
    }
}
