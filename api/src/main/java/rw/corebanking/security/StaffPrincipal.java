package rw.corebanking.security;

import java.io.Serializable;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.authority.SimpleGrantedAuthority;

/** The signed-in member of staff, kept in their session: their roles, and the permissions those roles give. */
public record StaffPrincipal(UUID id, String username, String fullName, UUID branchId, Set<String> roles, Set<String> permissions,
                             int sessionVersion) implements Serializable {

    public boolean has(Role role) {
        return roles.contains(role.name());
    }

    public boolean can(String permission) {
        return permissions.contains(permission);
    }

    /** Each permission (checked by hasAuthority) and each role as ROLE_x. */
    public List<GrantedAuthority> authorities() {
        List<GrantedAuthority> out = new ArrayList<>();
        permissions.forEach(p -> out.add(new SimpleGrantedAuthority(p)));
        roles.forEach(r -> out.add(new SimpleGrantedAuthority("ROLE_" + r)));
        return out;
    }
}
