package rw.corebanking.auth;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpSession;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import java.io.Serializable;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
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
import rw.corebanking.mail.Mailer;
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
 *
 * <p>Without their phone, a person may ask for a code by email instead (if their staff record has an address and
 * the installation allows it). Never within 24 hours of a password reset by email: the mailbox alone must not be
 * enough to get in.
 */
@RestController
@RequestMapping("/api/auth")
public class AuthController {

    static final String PENDING = "cb.pending";

    static final Duration EMAIL_CODE_VALID = Duration.ofMinutes(10);
    static final Duration EMAIL_CODE_RESEND = Duration.ofSeconds(60);
    static final Duration NO_EMAIL_CODE_AFTER_RESET = Duration.ofHours(24);
    static final int EMAIL_CODE_TRIES = 3;
    private static final SecureRandom RANDOM = new SecureRandom();

    /**
     * Between the password and the code: who, since when, a new authenticator secret being registered, and a code
     * sent by email (its hash, when it was sent, wrong tries so far).
     */
    record Pending(UUID staffId, Instant at, String newSecret, String emailCodeHash, Instant emailCodeAt, int emailTries)
            implements Serializable {
        Pending(UUID staffId, Instant at, String newSecret) {
            this(staffId, at, newSecret, null, null, 0);
        }
    }

    public record Credentials(@NotBlank @Size(max = 40) String username, @NotBlank @Size(max = 128) String password) {}

    public record NewPassword(@NotBlank @Size(max = 128) String newPassword) {}

    /** {@code via}: "app" (the default) or "email". */
    public record Code(@NotBlank @Size(max = 10) String code, @Size(max = 10) String via) {}

    private final StaffRepository staff;
    private final PasswordEncoder encoder;
    private final SecretBox box;
    private final AuditService audit;
    private final CoreProperties props;
    private final Clock clock;
    private final SecurityContextRepository contexts;
    private final PasswordResets resets;
    private final Mailer mailer;
    private final String dummyHash;

    public AuthController(StaffRepository staff, PasswordEncoder encoder, SecretBox box, AuditService audit,
                          CoreProperties props, Clock clock, SecurityContextRepository contexts, PasswordResets resets,
                          Mailer mailer) {
        this.staff = staff;
        this.encoder = encoder;
        this.box = box;
        this.audit = audit;
        this.props = props;
        this.clock = clock;
        this.contexts = contexts;
        this.resets = resets;
        this.mailer = mailer;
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
        return staff.byId(pending.staffId()).map(this::step).orElse(result(false, null));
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
        return step(s);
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
        return step(staff.byId(s.id()).orElseThrow());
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

    /** A six-digit code by email, in place of the authenticator app's code. */
    @PostMapping("/mfa/email")
    public Map<String, Object> emailCode(HttpServletRequest request) {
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
        checkEmailCodesAllowed(s, now);
        if (pending.emailCodeAt() != null && now.isBefore(pending.emailCodeAt().plus(EMAIL_CODE_RESEND))) {
            throw ApiException.conflict("email_code_wait");
        }
        String code = String.format("%06d", RANDOM.nextInt(1_000_000));
        request.getSession().setAttribute(PENDING,
                new Pending(pending.staffId(), now, pending.newSecret(), PasswordResets.hash(code), now, 0));
        mailer.send(s.email(), "Your Nezal Corebanking sign-in code: " + code, """
                Hello %s,

                Your code to sign in to Nezal Corebanking (%s) is:

                    %s

                It works once, for 10 minutes.

                If you are not signing in right now, someone knows your password: change it and tell your administrator.
                """.formatted(s.fullName(), props.bankName(), code));
        audit.record(s.id(), s.username(), "auth.email_code_sent", "staff", s.id(), Map.of());
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("sent", true);
        out.put("email", emailHint(s));
        return out;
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
        boolean byEmail = "email".equals(data.via());
        long step;
        if (byEmail) {
            checkEmailCodesAllowed(s, now);
            if (pending.emailCodeHash() == null || !now.isBefore(pending.emailCodeAt().plus(EMAIL_CODE_VALID))) {
                throw ApiException.invalid("email_code_expired", "code");
            }
            byte[] given = PasswordResets.hash(data.code().trim()).getBytes(StandardCharsets.US_ASCII);
            if (!MessageDigest.isEqual(given, pending.emailCodeHash().getBytes(StandardCharsets.US_ASCII))) {
                failed(s, now, "email_code");
                int tries = pending.emailTries() + 1;
                boolean spent = tries >= EMAIL_CODE_TRIES;  // after three wrong tries, the code stops working
                request.getSession().setAttribute(PENDING, new Pending(pending.staffId(), pending.at(), pending.newSecret(),
                        spent ? null : pending.emailCodeHash(), pending.emailCodeAt(), tries));
                throw ApiException.invalid(spent ? "email_code_expired" : "wrong_code", "code");
            }
            step = s.lastTotpStep();
        } else {
            String secret;
            if (s.mfaEnabled()) {
                secret = box.open(s.mfaSecret());
            } else if (pending.newSecret() != null) {
                secret = pending.newSecret();
            } else {
                throw ApiException.conflict("setup_first");
            }
            step = Totp.verify(secret, data.code().trim(), now, s.lastTotpStep());
            if (step < 0 || !staff.useTotpStep(s.id(), step)) {
                failed(s, now, "code");
                throw ApiException.invalid("wrong_code", "code");
            }
            if (!s.mfaEnabled()) {
                staff.update(s.id(), "mfa_secret = :secret, mfa_enabled = true", new MapSqlParameterSource().addValue("secret", box.seal(secret)));
                audit.record(s.id(), s.username(), "auth.mfa_registered", "staff", s.id(), Map.of());
            }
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
        audit.record(s.id(), s.username(), "auth.signed_in", "staff", s.id(), Map.of("via", byEmail ? "email" : "app"));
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

    private void checkEmailCodesAllowed(Staff s, Instant now) {
        if (emailHint(s) == null) {
            throw ApiException.conflict("email_codes_unavailable");
        }
        if (resets.resetByEmailSince(s.id(), now.minus(NO_EMAIL_CODE_AFTER_RESET))) {
            throw ApiException.conflict("authenticator_needed_after_reset");
        }
    }

    /** Where an email code would go, partly hidden (a***@bank.rw), or null when email codes are not offered. */
    private String emailHint(Staff s) {
        if (!props.login().emailCodes() || s.email() == null || s.email().isBlank()) {
            return null;
        }
        String e = s.email().trim();
        int at = e.indexOf('@');
        return at < 1 ? "your email address" : e.charAt(0) + "***" + e.substring(at);
    }

    /** Not signed in yet: the next step, and whether a code by email is on offer. */
    private Map<String, Object> step(Staff s) {
        Map<String, Object> out = result(false, next(s));
        out.put("email", emailHint(s));
        return out;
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
