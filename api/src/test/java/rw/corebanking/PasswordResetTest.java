package rw.corebanking;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.time.Duration;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.mail.SimpleMailMessage;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.web.servlet.ResultActions;
import rw.corebanking.security.Role;
import rw.corebanking.staff.Staff;
import rw.corebanking.staff.StaffRepository;

class PasswordResetTest extends BaseTest {

    private static final Pattern LINK = Pattern.compile("http://localhost:8088/reset-password\\?token=([A-Za-z0-9_-]+)");

    @Autowired
    TestSupport.RecordingMailSender mail;
    @Autowired
    StaffRepository staff;
    @Autowired
    PasswordEncoder encoder;
    @Autowired
    NamedParameterJdbcTemplate jdbc;

    private ResultActions call(String url, Object body) throws Exception {
        return mvc.perform(post(url).with(csrf()).contentType(MediaType.APPLICATION_JSON).content(write(body)));
    }

    private Staff withEmail(Role role) {
        Staff s = newStaff(role);
        jdbc.update("UPDATE staff SET email = :e WHERE id = :id",
                new MapSqlParameterSource().addValue("e", s.username() + "@example.rw").addValue("id", s.id()));
        return staff.byId(s.id()).orElseThrow();
    }

    /** The message sent to this address (mail goes out in the background, after the request). */
    private SimpleMailMessage mailTo(String address) throws InterruptedException {
        for (int i = 0; i < 100; i++) {
            for (SimpleMailMessage m : mail.sent) {
                if (m.getTo() != null && m.getTo()[0].equals(address)) {
                    return m;
                }
            }
            Thread.sleep(50);
        }
        return null;
    }

    private static String token(SimpleMailMessage m) {
        Matcher match = LINK.matcher(m.getText());
        assertThat(match.find()).as("a reset link in: " + m.getText()).isTrue();
        return match.group(1);
    }

    @Test
    void aLinkByEmailSetsANewPasswordOnceAndKeepsTheAuthenticator() throws Exception {
        Staff s = withEmail(Role.FINANCE);
        jdbc.update("UPDATE staff SET mfa_enabled = true, mfa_secret = 'x', failed_logins = 5, locked_until = now() + interval '10 minutes' WHERE id = :id",
                Map.of("id", s.id()));

        call("/api/auth/forgot", Map.of("username", s.username())).andExpect(status().isOk()).andExpect(jsonPath("$.sent").value(true));
        SimpleMailMessage m = mailTo(s.email());
        assertThat(m).isNotNull();
        assertThat(m.getSubject()).contains("Reset your Nezal Corebanking password");
        String token = token(m);

        call("/api/auth/reset", Map.of("token", token, "new_password", "short")).andExpect(status().isUnprocessableEntity());
        call("/api/auth/reset", Map.of("token", token, "new_password", "a brand new long password")).andExpect(status().isOk());

        Staff after = staff.byId(s.id()).orElseThrow();
        assertThat(encoder.matches("a brand new long password", after.passwordHash())).isTrue();
        assertThat(after.mfaEnabled()).isTrue();          // the authenticator is still needed to sign in
        assertThat(after.lockedUntil()).isNull();
        assertThat(after.sessionVersion()).isGreaterThan(s.sessionVersion());  // other sessions end

        call("/api/auth/reset", Map.of("token", token, "new_password", "another long password here"))
                .andExpect(status().isUnprocessableEntity()).andExpect(jsonPath("$.code").value("reset_link_invalid"));
    }

    @Test
    void theAnswerIsTheSameForEveryUsernameAndNoMailGoesToUnknownPeople() throws Exception {
        Staff noEmail = newStaff(Role.AUDITOR);
        int before = mail.sent.size();
        call("/api/auth/forgot", Map.of("username", "nobody-" + UUID.randomUUID().toString().substring(0, 8)))
                .andExpect(status().isOk()).andExpect(jsonPath("$.sent").value(true));
        call("/api/auth/forgot", Map.of("username", noEmail.username()))
                .andExpect(status().isOk()).andExpect(jsonPath("$.sent").value(true));
        Thread.sleep(300);
        assertThat(mail.sent.size()).isEqualTo(before);
    }

    @Test
    void aLinkExpiresAfterThirtyMinutesAndAskingAgainCancelsTheEarlierOne() throws Exception {
        Staff s = withEmail(Role.OPERATIONS);
        call("/api/auth/forgot", Map.of("username", s.username())).andExpect(status().isOk());
        String first = token(mailTo(s.email()));

        clock.advance(Duration.ofMinutes(3));
        mail.sent.clear();
        call("/api/auth/forgot", Map.of("username", s.username())).andExpect(status().isOk());
        String second = token(mailTo(s.email()));
        call("/api/auth/reset", Map.of("token", first, "new_password", "a brand new long password"))
                .andExpect(jsonPath("$.code").value("reset_link_invalid"));

        clock.advance(Duration.ofMinutes(31));
        call("/api/auth/reset", Map.of("token", second, "new_password", "a brand new long password"))
                .andExpect(jsonPath("$.code").value("reset_link_invalid"));
    }
}
