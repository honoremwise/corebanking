package rw.corebanking.security;

import org.springframework.http.HttpStatus;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import rw.corebanking.common.ApiException;

public final class CurrentStaff {

    private CurrentStaff() {}

    /** The member of staff making this request. */
    public static StaffPrincipal get() {
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        if (auth != null && auth.getPrincipal() instanceof StaffPrincipal staff) {
            return staff;
        }
        throw new ApiException(HttpStatus.UNAUTHORIZED, "signed_out");
    }
}
