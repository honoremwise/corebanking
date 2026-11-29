package rw.corebanking.security;

import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpSession;
import java.io.IOException;
import java.util.Optional;
import org.springframework.http.MediaType;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.filter.OncePerRequestFilter;
import rw.corebanking.common.ErrorHandler;
import rw.corebanking.staff.StaffRepository;

/**
 * Ends a session at once when the person was deactivated, or their roles, password or authenticator were changed
 * since they signed in (the staff record's session version moved on).
 */
public class StaffSessionFilter extends OncePerRequestFilter {

    private final StaffRepository staff;
    private final ObjectMapper json;

    public StaffSessionFilter(StaffRepository staff, ObjectMapper json) {
        this.staff = staff;
        this.json = json;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        if (auth != null && auth.getPrincipal() instanceof StaffPrincipal p) {
            Optional<int[]> state = staff.sessionState(p.id());
            if (state.isEmpty() || state.get()[0] == 0 || state.get()[1] != p.sessionVersion()) {
                HttpSession session = request.getSession(false);
                if (session != null) {
                    session.invalidate();
                }
                SecurityContextHolder.clearContext();
                response.setStatus(HttpServletResponse.SC_UNAUTHORIZED);
                response.setContentType(MediaType.APPLICATION_JSON_VALUE);
                json.writeValue(response.getOutputStream(), ErrorHandler.body("signed_out", null));
                return;
            }
        }
        chain.doFilter(request, response);
    }
}
