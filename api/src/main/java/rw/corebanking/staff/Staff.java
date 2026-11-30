package rw.corebanking.staff;

import java.time.Instant;
import java.util.Set;
import java.util.UUID;
import rw.corebanking.security.StaffPrincipal;

/** A member of staff as stored (password hash and authenticator secret included: never sent to a screen). */
public record Staff(UUID id, String username, String fullName, String email, UUID branchId, String passwordHash,
                    boolean mustChangePassword, String mfaSecret, boolean mfaEnabled, long lastTotpStep, boolean active,
                    int failedLogins, Instant lockedUntil, int sessionVersion, Instant lastLoginAt, Instant createdAt,
                    Set<String> roles, Set<String> permissions) {

    public boolean lockedAt(Instant now) {
        return lockedUntil != null && lockedUntil.isAfter(now);
    }

    public StaffPrincipal principal() {
        return new StaffPrincipal(id, username, fullName, branchId, roles, permissions, sessionVersion);
    }
}
