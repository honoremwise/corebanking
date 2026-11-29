package rw.corebanking.auth;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import rw.corebanking.audit.AuditService;
import rw.corebanking.common.ApiException;
import rw.corebanking.config.CoreProperties;
import rw.corebanking.mail.Mailer;
import rw.corebanking.security.ClientIp;
import rw.corebanking.staff.PasswordPolicy;
import rw.corebanking.staff.Staff;
import rw.corebanking.staff.StaffRepository;

/**
 * "Forgot your password?": a link sent to the email address on the person's staff record. The link works once,
 * for 30 minutes, and only sets a new password: signing in still needs the code from their authenticator app, so
 * someone who reads the email cannot get in with it alone. The answer is the same whether or not the username
 * exists or has an email address.
 */
@Service
public class PasswordResets {

    static final Duration VALID_FOR = Duration.ofMinutes(30);
    static final Duration RESEND_AFTER = Duration.ofMinutes(2);
    private static final SecureRandom RANDOM = new SecureRandom();

    private final NamedParameterJdbcTemplate jdbc;
    private final StaffRepository staff;
    private final PasswordEncoder encoder;
    private final AuditService audit;
    private final Mailer mailer;
    private final CoreProperties props;
    private final Clock clock;

    public PasswordResets(NamedParameterJdbcTemplate jdbc, StaffRepository staff, PasswordEncoder encoder, AuditService audit,
                          Mailer mailer, CoreProperties props, Clock clock) {
        this.jdbc = jdbc;
        this.staff = staff;
        this.encoder = encoder;
        this.audit = audit;
        this.mailer = mailer;
        this.props = props;
        this.clock = clock;
    }

    /** Why a link is sent: decides how long it works and what the email says. */
    public enum Purpose { RESET, WELCOME, ADMIN_RESET }

    static final Duration WELCOME_VALID_FOR = Duration.ofDays(3);
    static final Duration ADMIN_RESET_VALID_FOR = Duration.ofHours(24);

    /** "Forgot your password?": the same answer whoever asks; one email every two minutes at most. */
    @Transactional
    public void request(String username) {
        String name = username.trim().toLowerCase();
        Staff s = staff.byUsername(name).orElse(null);
        if (s == null || !s.active() || s.email() == null || s.email().isBlank()) {
            audit.record(s == null ? null : s.id(), name, "auth.reset_refused", "staff", s == null ? null : s.id(),
                    Map.of("reason", s == null ? "unknown" : !s.active() ? "inactive" : "no_email"));
            return;
        }
        Integer recent = jdbc.queryForObject("SELECT count(*) FROM password_resets WHERE staff_id = :id AND created_at > :since",
                new MapSqlParameterSource().addValue("id", s.id())
                        .addValue("since", StaffRepository.odt(clock.instant().minus(RESEND_AFTER))), Integer.class);
        if (recent != null && recent > 0) {
            return;
        }
        issue(s, Purpose.RESET);
    }

    /**
     * A link for someone else: a new member of staff choosing their first password (WELCOME, 3 days), or a reset an
     * administrator asked for (ADMIN_RESET, 24 hours). The administrator never knows the password.
     */
    @Transactional
    public void send(Staff s, Purpose purpose) {
        if (s.email() == null || s.email().isBlank()) {
            throw ApiException.invalid("email_required", "email");
        }
        if (!s.active()) {
            throw ApiException.conflict("inactive");
        }
        issue(s, purpose);
    }

    private void issue(Staff s, Purpose purpose) {
        Instant now = clock.instant();
        Duration valid = switch (purpose) {
            case RESET -> VALID_FOR;
            case WELCOME -> WELCOME_VALID_FOR;
            case ADMIN_RESET -> ADMIN_RESET_VALID_FOR;
        };
        // Earlier links stop working (expired, not "used": used means a password was actually reset with it). A second
        // back, because the database keeps microseconds and rounds: "now" could be stored a moment after now.
        jdbc.update("""
                UPDATE password_resets SET expires_at = CAST(:now AS timestamptz) - interval '1 second'
                WHERE staff_id = :id AND used_at IS NULL AND expires_at > :now
                """, new MapSqlParameterSource().addValue("id", s.id()).addValue("now", StaffRepository.odt(now)));
        byte[] raw = new byte[32];
        RANDOM.nextBytes(raw);
        String token = Base64.getUrlEncoder().withoutPadding().encodeToString(raw);
        jdbc.update("""
                INSERT INTO password_resets (id, staff_id, token_hash, created_at, expires_at, ip)
                VALUES (:id, :staff, :hash, :now, :expires, :ip)
                """, new MapSqlParameterSource().addValue("id", UUID.randomUUID()).addValue("staff", s.id())
                .addValue("hash", hash(token)).addValue("now", StaffRepository.odt(now))
                .addValue("expires", StaffRepository.odt(now.plus(valid))).addValue("ip", ClientIp.current()));
        audit.record(switch (purpose) {
            case RESET -> "auth.reset_requested";
            case WELCOME -> "staff.welcome_sent";
            case ADMIN_RESET -> "staff.reset_link_sent";
        }, "staff", s.id(), Map.of("username", s.username()));
        String link = props.publicUrl().replaceAll("/+$", "") + "/reset-password?token=" + token;
        switch (purpose) {
            case WELCOME -> mailer.send(s.email(), "Welcome to Nezal Corebanking: choose your password", """
                    Hello %s,

                    An account was made for you in Nezal Corebanking at %s. Your username is: %s

                    To choose your password, open this link within 3 days. It works once:
                    %s

                    Then sign in and set up an authenticator app on your phone (Google Authenticator, Microsoft
                    Authenticator, Authy...). Nobody else knows your password: never share it.
                    """.formatted(s.fullName(), props.bankName(), s.username(), link));
            case ADMIN_RESET -> mailer.send(s.email(), "Reset your Nezal Corebanking password", """
                    Hello %s,

                    An administrator at %s sent you a link to choose a new password for your account (%s).

                    Open this link within 24 hours. It works once:
                    %s

                    You will still need the code from your authenticator app to sign in. If you did not ask for this,
                    tell your administrator.
                    """.formatted(s.fullName(), props.bankName(), s.username(), link));
            case RESET -> mailer.send(s.email(), "Reset your Nezal Corebanking password", """
                    Hello %s,

                    Someone asked to reset the password of your Nezal Corebanking account (%s) at %s.

                    To choose a new password, open this link within 30 minutes. It works once:
                    %s

                    You will still need the code from your authenticator app to sign in.

                    If you did not ask for this, ignore this email: your password stays as it is. Tell your administrator
                    if it happens again.
                    """.formatted(s.fullName(), s.username(), props.bankName(), link));
        }
    }

    @Transactional
    public void reset(String token, String newPassword) {
        List<Link> rows = jdbc.query("""
                SELECT id, staff_id, expires_at, used_at FROM password_resets WHERE token_hash = :hash FOR UPDATE
                """, Map.of("hash", hash(token.trim())), (rs, i) -> new Link(rs.getObject("id", UUID.class),
                rs.getObject("staff_id", UUID.class), rs.getObject("expires_at", OffsetDateTime.class).toInstant(),
                rs.getObject("used_at", OffsetDateTime.class) != null));
        Instant now = clock.instant();
        if (rows.isEmpty() || rows.get(0).used() || !now.isBefore(rows.get(0).expiresAt())) {
            throw ApiException.invalid("reset_link_invalid", "token");
        }
        UUID id = rows.get(0).id();
        Staff s = staff.byId(rows.get(0).staffId()).orElse(null);
        if (s == null || !s.active()) {
            throw ApiException.invalid("reset_link_invalid", "token");
        }
        PasswordPolicy.check(newPassword, s.username(), "new_password");
        staff.update(s.id(), "password_hash = :hash, must_change_password = false, failed_logins = 0, locked_until = NULL, "
                + "session_version = session_version + 1", new MapSqlParameterSource().addValue("hash", encoder.encode(newPassword)));
        jdbc.update("UPDATE password_resets SET used_at = :now WHERE id = :id",
                new MapSqlParameterSource().addValue("id", id).addValue("now", StaffRepository.odt(now)));
        audit.record(s.id(), s.username(), "auth.password_reset_by_email", "staff", s.id(), Map.of());
    }

    /** Whether this person's password was reset with an email link since then. */
    public boolean resetByEmailSince(UUID staffId, Instant since) {
        Integer n = jdbc.queryForObject("SELECT count(*) FROM password_resets WHERE staff_id = :id AND used_at > :since",
                new MapSqlParameterSource().addValue("id", staffId).addValue("since", StaffRepository.odt(since)), Integer.class);
        return n != null && n > 0;
    }

    private record Link(UUID id, UUID staffId, Instant expiresAt, boolean used) {}

    static String hash(String token) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(token.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
