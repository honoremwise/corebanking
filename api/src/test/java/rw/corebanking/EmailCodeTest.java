package rw.corebanking;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.time.Duration;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.mail.SimpleMailMessage;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.test.web.servlet.ResultActions;
import rw.corebanking.security.Role;
import rw.corebanking.staff.Staff;
import rw.corebanking.staff.StaffRepository;

/** Signing in with a code sent by email, for staff without their phone. */
class EmailCodeTest extends BaseTest {

    private static final Pattern CODE = Pattern.compile("sign-in code: (\\d{6})");
    private static final Pattern LINK = Pattern.compile("reset-password\\?token=([A-Za-z0-9_-]+)");

    @Autowired
    TestSupport.RecordingMailSender mail;
    @Autowired
    StaffRepository staff;
    @Autowired
    NamedParameterJdbcTemplate jdbc;

    private ResultActions postJson(String url, Object body, MockHttpSession session) throws Exception {
        return mvc.perform(post(url).session(session).with(csrf()).contentType(MediaType.APPLICATION_JSON).content(write(body)));
    }

    private Staff withEmail(Role role) {
        Staff s = newStaff(role);
        jdbc.update("UPDATE staff SET email = :e WHERE id = :id",
                new MapSqlParameterSource().addValue("e", s.username() + "@example.rw").addValue("id", s.id()));
        return staff.byId(s.id()).orElseThrow();
    }

    /** The newest message to this address whose subject or text matches, waiting for the background send. */
    private String find(String address, Pattern pattern) throws InterruptedException {
        for (int i = 0; i < 100; i++) {
            String found = null;
            for (SimpleMailMessage m : mail.sent) {
                if (m.getTo() != null && m.getTo()[0].equals(address)) {
                    Matcher match = pattern.matcher(m.getSubject() + "\n" + m.getText());
                    if (match.find()) {
                        found = match.group(1);
                    }
                }
            }
            if (found != null) {
                return found;
            }
            Thread.sleep(50);
        }
        throw new AssertionError("no matching email to " + address);
    }

    private MockHttpSession passwordStep(Staff s) throws Exception {
        MockHttpSession session = new MockHttpSession();
        postJson("/api/auth/login", Map.of("username", s.username(), "password", PASSWORD), session)
                .andExpect(status().isOk()).andExpect(jsonPath("$.email").value(s.username().charAt(0) + "***@example.rw"));
        return session;
    }

    @Test
    void aCodeByEmailSignsInInsteadOfTheApp() throws Exception {
        Staff s = withEmail(Role.FINANCE);
        MockHttpSession session = passwordStep(s);
        mvc.perform(get("/api/me").session(session)).andExpect(status().isUnauthorized());

        postJson("/api/auth/mfa/email", Map.of(), session).andExpect(status().isOk()).andExpect(jsonPath("$.sent").value(true));
        String code = find(s.email(), CODE);
        postJson("/api/auth/mfa/email", Map.of(), session).andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("email_code_wait"));  // one code a minute

        String wrong = code.equals("000000") ? "111111" : "000000";
        postJson("/api/auth/mfa", Map.of("code", wrong, "via", "email"), session)
                .andExpect(status().isUnprocessableEntity()).andExpect(jsonPath("$.code").value("wrong_code"));
        postJson("/api/auth/mfa", Map.of("code", code, "via", "email"), session)
                .andExpect(status().isOk()).andExpect(jsonPath("$.signed_in").value(true));
        mvc.perform(get("/api/me").session(session)).andExpect(status().isOk()).andExpect(jsonPath("$.username").value(s.username()));
        assertThat(staff.byId(s.id()).orElseThrow().mfaEnabled()).isFalse();  // no app was registered on the way
    }

    @Test
    void aCodeStopsWorkingAfterTenMinutesOrThreeWrongTries() throws Exception {
        Staff s = withEmail(Role.AUDITOR);
        MockHttpSession session = passwordStep(s);
        postJson("/api/auth/mfa/email", Map.of(), session).andExpect(status().isOk());
        String code = find(s.email(), CODE);
        String wrong = code.equals("000000") ? "111111" : "000000";
        postJson("/api/auth/mfa", Map.of("code", wrong, "via", "email"), session).andExpect(jsonPath("$.code").value("wrong_code"));
        postJson("/api/auth/mfa", Map.of("code", wrong, "via", "email"), session).andExpect(jsonPath("$.code").value("wrong_code"));
        postJson("/api/auth/mfa", Map.of("code", wrong, "via", "email"), session).andExpect(jsonPath("$.code").value("email_code_expired"));
        postJson("/api/auth/mfa", Map.of("code", code, "via", "email"), session).andExpect(jsonPath("$.code").value("email_code_expired"));

        MockHttpSession later = passwordStep(s);
        postJson("/api/auth/mfa/email", Map.of(), later).andExpect(status().isOk());
        Thread.sleep(200);
        mail.sent.clear();
        clock.advance(Duration.ofSeconds(61));
        postJson("/api/auth/mfa/email", Map.of(), later).andExpect(status().isOk());
        String fresh = find(s.email(), CODE);
        clock.advance(Duration.ofMinutes(10));
        postJson("/api/auth/mfa", Map.of("code", fresh, "via", "email"), later)
                .andExpect(status().isUnauthorized()).andExpect(jsonPath("$.code").value("sign_in_again"));
    }

    @Test
    void theMailboxAloneNeverGetsSomeoneIn() throws Exception {
        Staff s = withEmail(Role.OPERATIONS);
        postJson("/api/auth/forgot", Map.of("username", s.username()), new MockHttpSession()).andExpect(status().isOk());
        String token = find(s.email(), LINK);
        postJson("/api/auth/reset", Map.of("token", token, "new_password", "a brand new long password"), new MockHttpSession())
                .andExpect(status().isOk());

        MockHttpSession session = new MockHttpSession();
        postJson("/api/auth/login", Map.of("username", s.username(), "password", "a brand new long password"), session)
                .andExpect(status().isOk());
        postJson("/api/auth/mfa/email", Map.of(), session).andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("authenticator_needed_after_reset"));
        postJson("/api/auth/mfa", Map.of("code", "123456", "via", "email"), session).andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("authenticator_needed_after_reset"));

        clock.advance(Duration.ofHours(25));
        MockHttpSession nextDay = new MockHttpSession();
        postJson("/api/auth/login", Map.of("username", s.username(), "password", "a brand new long password"), nextDay)
                .andExpect(status().isOk());
        postJson("/api/auth/mfa/email", Map.of(), nextDay).andExpect(status().isOk());
    }

    @Test
    void noEmailAddressNoEmailCode() throws Exception {
        Staff s = newStaff(Role.FINANCE);
        MockHttpSession session = new MockHttpSession();
        postJson("/api/auth/login", Map.of("username", s.username(), "password", PASSWORD), session)
                .andExpect(status().isOk()).andExpect(jsonPath("$.email").value(org.hamcrest.Matchers.nullValue()));
        postJson("/api/auth/mfa/email", Map.of(), session).andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("email_codes_unavailable"));
    }
}
