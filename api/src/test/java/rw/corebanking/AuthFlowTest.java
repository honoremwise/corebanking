package rw.corebanking;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.fasterxml.jackson.databind.JsonNode;
import java.time.Duration;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.ResultActions;
import rw.corebanking.security.Role;
import rw.corebanking.security.Totp;
import rw.corebanking.staff.Staff;

class AuthFlowTest extends BaseTest {

    private ResultActions postJson(String url, Object body, MockHttpSession session) throws Exception {
        return mvc.perform(post(url).session(session).with(csrf()).contentType(MediaType.APPLICATION_JSON).content(write(body)));
    }

    private String code(String secret) {
        return Totp.code(secret, Totp.step(clock.instant()));
    }

    /** Signs in with password and authenticator, registering one on the first time; returns the secret. */
    private String signIn(Staff s, MockHttpSession session, String secret) throws Exception {
        clock.advance(Duration.ofSeconds(31));  // a fresh code each time
        MvcResult login = postJson("/api/auth/login", Map.of("username", s.username(), "password", PASSWORD), session)
                .andExpect(status().isOk()).andReturn();
        if (secret == null) {
            assertThat(body(login).get("next").asText()).isEqualTo("mfa_setup");
            JsonNode setup = body(mvc.perform(get("/api/auth/mfa/setup").session(session)).andExpect(status().isOk()).andReturn());
            secret = setup.get("secret").asText();
            assertThat(setup.get("uri").asText()).startsWith("otpauth://totp/Test%20Bank:" + s.username());
        } else {
            assertThat(body(login).get("next").asText()).isEqualTo("mfa");
        }
        postJson("/api/auth/mfa", Map.of("code", code(secret)), session)
                .andExpect(status().isOk()).andExpect(jsonPath("$.signed_in").value(true));
        return secret;
    }

    @Test
    void passwordThenAuthenticatorCode() throws Exception {
        Staff s = newStaff(Role.FINANCE);
        MockHttpSession session = new MockHttpSession();

        MvcResult state = mvc.perform(get("/api/auth/state").session(session)).andExpect(status().isOk()).andReturn();
        assertThat(state.getResponse().getHeaders("Set-Cookie")).anyMatch(c -> c.startsWith("cb_csrf="));
        mvc.perform(post("/api/auth/login").session(session).contentType(MediaType.APPLICATION_JSON)
                .content(write(Map.of("username", s.username(), "password", PASSWORD)))).andExpect(status().isForbidden());  // no CSRF header

        postJson("/api/auth/login", Map.of("username", s.username(), "password", "wrong password here"), session)
                .andExpect(status().isUnauthorized()).andExpect(jsonPath("$.code").value("invalid_login"));
        postJson("/api/auth/login", Map.of("username", "nobody-here", "password", PASSWORD), session)
                .andExpect(status().isUnauthorized()).andExpect(jsonPath("$.code").value("invalid_login"));
        mvc.perform(get("/api/me").session(session)).andExpect(status().isUnauthorized());

        String secret = signIn(s, session, null);
        mvc.perform(get("/api/me").session(session)).andExpect(status().isOk())
                .andExpect(jsonPath("$.username").value(s.username()))
                .andExpect(jsonPath("$.roles[0]").value("FINANCE"))
                .andExpect(jsonPath("$.business_date.status").value("OPEN"));

        // Signed out, then in again with the registered app; the same code cannot be used twice.
        postJson("/api/auth/logout", Map.of(), session).andExpect(status().isOk());
        mvc.perform(get("/api/me").session(session)).andExpect(status().isUnauthorized());
        MockHttpSession again = new MockHttpSession();
        signIn(s, again, secret);
        String used = code(secret);
        MockHttpSession third = new MockHttpSession();
        postJson("/api/auth/login", Map.of("username", s.username(), "password", PASSWORD), third).andExpect(status().isOk());
        postJson("/api/auth/mfa", Map.of("code", used), third).andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.code").value("wrong_code"));
    }

    @Test
    void fiveFailuresLockTheAccountForFifteenMinutes() throws Exception {
        Staff s = newStaff(Role.AUDITOR);
        MockHttpSession session = new MockHttpSession();
        for (int i = 0; i < 5; i++) {
            postJson("/api/auth/login", Map.of("username", s.username(), "password", "not the password!"), session)
                    .andExpect(status().isUnauthorized());
        }
        postJson("/api/auth/login", Map.of("username", s.username(), "password", PASSWORD), session)
                .andExpect(status().isLocked()).andExpect(jsonPath("$.code").value("locked"));
        clock.advance(Duration.ofMinutes(16));
        postJson("/api/auth/login", Map.of("username", s.username(), "password", PASSWORD), session).andExpect(status().isOk());
    }

    @Test
    void aOneTimePasswordIsChangedFirst() throws Exception {
        Staff s = newStaff(true, Role.AUDITOR);
        MockHttpSession session = new MockHttpSession();
        postJson("/api/auth/login", Map.of("username", s.username(), "password", PASSWORD), session)
                .andExpect(jsonPath("$.next").value("change_password"));
        mvc.perform(get("/api/auth/mfa/setup").session(session)).andExpect(status().isConflict());
        postJson("/api/auth/password", Map.of("new_password", "short"), session)
                .andExpect(status().isUnprocessableEntity()).andExpect(jsonPath("$.code").value("password_too_short"));
        postJson("/api/auth/password", Map.of("new_password", PASSWORD), session)
                .andExpect(jsonPath("$.code").value("password_unchanged"));
        postJson("/api/auth/password", Map.of("new_password", "a much better passphrase"), session)
                .andExpect(status().isOk()).andExpect(jsonPath("$.next").value("mfa_setup"));
    }

    @Test
    void deactivatingSomeoneEndsTheirSession() throws Exception {
        Staff s = newStaff(Role.AUDITOR);
        Staff admin = newStaff(Role.ADMIN);
        MockHttpSession session = new MockHttpSession();
        signIn(s, session, null);
        mvc.perform(get("/api/me").session(session)).andExpect(status().isOk());
        mvc.perform(post("/api/staff/" + s.id() + "/deactivate").with(as(admin)).with(csrf())).andExpect(status().isOk());
        mvc.perform(get("/api/me").session(session)).andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("signed_out"));
    }
}
