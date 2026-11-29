package rw.corebanking.security;

import java.io.Serializable;
import java.util.Set;
import java.util.UUID;

/** The signed-in member of staff, kept in their session. */
public record StaffPrincipal(UUID id, String username, String fullName, UUID branchId, Set<Role> roles,
                             int sessionVersion) implements Serializable {

    public boolean has(Role role) {
        return roles.contains(role);
    }
}
