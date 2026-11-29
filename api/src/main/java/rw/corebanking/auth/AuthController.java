package rw.corebanking.auth;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpSession;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import java.io.Serializable;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContext;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.web.context.SecurityContextRepository;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import rw.corebanking.audit.AuditService;
import rw.corebanking.common.ApiException;
import rw.corebanking.config.CoreProperties;
import rw.corebanking.security.SecretBox;
import rw.corebanking.security.StaffPrincipal;
import rw.corebanking.security.Totp;
import rw.corebanking.staff.PasswordPolicy;
import rw.corebanking.staff.Staff;
import rw.corebanking.staff.StaffRepository;

/**
 * Signing in takes two steps: the password, then a code from the person's authenticator app (BNR Regulation
 * 50/2022 asks for multi-factor authentication). On first sign-in the one-time password is changed and the app is
 * registered. Five wrong passwords or codes lock the account for 15 minutes.
 */
@RestController
@RequestMapping("/api/auth")
public class AuthController {

    static final String PENDING = "cb.pending";

    /** Between the password and the code: who, since when, and a new authenticator secret being registered. */
    record Pending(UUID staffId, Instant at, String newSecret) implements Serializable {}

    public record Credentials(@NotBlank @Size(max = 40) String username, @NotBlank @Size(max = 128) String password) {}

    public record NewPassword(@NotBlank @Size(max = 128) String newPassword) {}

    public record Code(@NotBlank @Size(max = 10) String code) {}

    private final StaffRepository staff;
    private final PasswordEncoder encoder;
    private final SecretBox box;
    private final AuditService audit;
    private final CoreProperties props;
    private final Clock clock;
    private final SecurityContextRepository contexts;
    private final String dummyHash;

    public AuthController(StaffRepository staff, PasswordEncoder encoder, SecretBox box, AuditService audit,
                          CoreProperties props, Clock clock, SecurityContextRepository contexts) {
        this.staff = staff;
        this.encoder = encoder;
        this.box = box;
        this.audit = audit;
        this.props = props;
        this.clock = clock;
        this.contexts = contexts;
        this.dummyHash = encoder.encode(UUID.randomUUID().toString());
    }

    /** Where the person is in signing in. Also hands the screens their CSRF cookie. */
    @GetMapping("/state")
    public Map<String, Object> state(HttpServletRequest request) {
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        if (auth != null && auth.getPrincipal() instanceof StaffPrincipal) {
            return result(true, null);
        }
        Pending pending = pending(request, false);
        if (pending == null) {
            return result(false, null);
        }
        return staff.byId(pending.staffId()).map(s -> result(false, next(s))).orElse(result(false, null));
    }

    @PostMapping("/login")
    public Map<String, Object> login(@Valid @RequestBody Credentials data, HttpServletRequest request) {
        Instant now = clock.instant();
        Staff s = staff.byUsername(data.username()).orElse(null);
        if (s == null || !s.active()) {
            encoder.matches(data.password(), dummyHash);  // the same time whether or not the username exists
            audit.record(null, data.username().trim().toLowerCase(), "auth.failed", "staff", null, Map.of("reason", "unknown"));
            throw new ApiException(HttpStatus.UNAUTHORIZED, "invalid_login");
        }
        if (s.lockedAt(now)) {
            throw new ApiException(HttpStatus.LOCKED, "locked");
        }
        if (!encoder.matches(data.password(), s.passwordHash())) {
            failed(s, now, "password");
            throw new ApiException(HttpStatus.UNAUTHORIZED, "invalid_login");
        }
        request.getSession(true);
        request.changeSessionId();
        request.getSession().setAttribute(PENDING, new Pending(s.id(), now, null));
        return result(false, next(s));
    }

    /** The first sign-in replaces the one-time password an administrator gave. */
    @PostMapping("/password")
    public Map<String, Object> changePassword(@Valid @RequestBody NewPassword data, HttpServletRequest request) {
        Staff s = pendingStaff(request);
        if (!s.mustChangePassword()) {
            throw ApiException.conflict("not_needed");
        }
        PasswordPolicy.check(data.newPassword(), s.username(), "new_password");
        if (encoder.matches(data.newPassword(), s.passwordHash())) {
            throw ApiException.invalid("password_unchanged", "new_password");
        }
        staff.update(s.id(), "password_hash = :hash, must_change_password = false",
                new MapSqlParameterSource().addValue("hash", encoder.encode(data.newPassword())));
        audit.record(s.id(), s.username(), "auth.password_changed", "staff", s.id(), Map.of());
        return result(false, next(staff.byId(s.id()).orElseThrow()));
    }

    /** A new authenticator secret to register (shown once, as text and a QR code). */
    @GetMapping("/mfa/setup")
    public Map<String, Object> mfaSetup(HttpServletRequest request) {
        Staff s = pendingStaff(request);
        if (s.mustChangePassword()) {
            throw ApiException.conflict("change_password_first");
        }
        if (s.mfaEnabled()) {
            throw ApiException.conflict("already_registered");
        }
        Pending pending = pending(request, true);
        String secret = pending.newSecret() != null ? pending.newSecret() : Totp.newSecret();
        request.getSession().setAttribute(PENDING, new Pending(pending.staffId(), pending.at(), secret));
        return Map.of("secret", secret, "uri", Totp.uri(props.bankName(), s.username(), secret));
    }

    @PostMapping("/mfa")
    public Map<String, Object> mfa(@Valid @RequestBody Code data, HttpServletRequest request, HttpServletResponse response) {
        Instant now = clock.instant();
        Staff s = pendingStaff(request);
        Pending pending = pending(request, true);
        if (s.mustChangePassword()) {
            throw ApiException.conflict("change_password_first");
        }
        if (s.lockedAt(now)) {
            request.getSession().removeAttribute(PENDING);
            throw new ApiException(HttpStatus.LOCKED, "locked");
        }
        String secret;
        if (s.mfaEnabled()) {
            secret = box.open(s.mfaSecret());
        } else if (pending.newSecret() != null) {
            secret = pending.newSecret();
        } else {
            throw ApiException.conflict("setup_first");
        }
        long step = Totp.verify(secret, data.code().trim(), now, s.lastTotpStep());
        if (step < 0 || !staff.useTotpStep(s.id(), step)) {
            failed(s, now, "code");
            throw ApiException.invalid("wrong_code", "code");
        }
        if (!s.mfaEnabled()) {
            staff.update(s.id(), "mfa_secret = :secret, mfa_enabled = true", new MapSqlParameterSource().addValue("secret", box.seal(secret)));
            audit.record(s.id(), s.username(), "auth.mfa_registered", "staff", s.id(), Map.of());
        }
        staff.loginSucceeded(s.id(), step, now);
        Staff fresh = staff.byId(s.id()).orElseThrow();
        StaffPrincipal principal = fresh.principal();
        List<SimpleGrantedAuthority> authorities = principal.roles().stream()
                .map(r -> new SimpleGrantedAuthority("ROLE_" + r.name())).toList();
        request.changeSessionId();
        HttpSession session = request.getSession();
        session.removeAttribute(PENDING);
        SecurityContext context = SecurityContextHolder.createEmptyContext();
        context.setAuthentication(UsernamePasswordAuthenticationToken.authenticated(principal, null, authorities));
        SecurityContextHolder.setContext(context);
        contexts.saveContext(context, request, response);
        audit.record(s.id(), s.username(), "auth.signed_in", "staff", s.id(), Map.of());
        return result(true, null);
    }

    @PostMapping("/logout")
    public Map<String, Object> logout(HttpServletRequest request) {
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        if (auth != null && auth.getPrincipal() instanceof StaffPrincipal p) {
            audit.record(p.id(), p.username(), "auth.signed_out", "staff", p.id(), Map.of());
        }
        HttpSession session = request.getSession(false);
        if (session != null) {
            session.invalidate();
        }
        SecurityContextHolder.clearContext();
        return result(false, null);
    }

    private void failed(Staff s, Instant now, String what) {
        Instant lockUntil = now.plus(Duration.ofMinutes(props.login().lockMinutes()));
        staff.loginFailed(s.id(), props.login().maxFailures(), lockUntil);
        Map<String, Object> details = new LinkedHashMap<>();
        details.put("reason", what);
        details.put("failures", s.failedLogins() + 1);
        audit.record(s.id(), s.username(), "auth.failed", "staff", s.id(), details);
        if (s.failedLogins() + 1 >= props.login().maxFailures()) {
            audit.record(s.id(), s.username(), "auth.locked", "staff", s.id(), Map.of("until", lockUntil.toString()));
        }
    }

    private static String next(Staff s) {
        if (s.mustChangePassword()) {
            return "change_password";
        }
        return s.mfaEnabled() ? "mfa" : "mfa_setup";
    }

    private Pending pending(HttpServletRequest request, boolean required) {
        HttpSession session = request.getSession(false);
        Object value = session == null ? null : session.getAttribute(PENDING);
        if (value instanceof Pending p
                && p.at().plus(Duration.ofMinutes(props.login().pendingMinutes())).isAfter(clock.instant())) {
            return p;
        }
        if (required) {
            throw new ApiException(HttpStatus.UNAUTHORIZED, "sign_in_again");
        }
        return null;
    }

    private Staff pendingStaff(HttpServletRequest request) {
        Pending p = pending(request, true);
        Staff s = staff.byId(p.staffId()).orElse(null);
        if (s == null || !s.active()) {
            throw new ApiException(HttpStatus.UNAUTHORIZED, "sign_in_again");
        }
        return s;
    }

    private static Map<String, Object> result(boolean signedIn, String next) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("signed_in", signedIn);
        out.put("next", next);
        return out;
    }
}
