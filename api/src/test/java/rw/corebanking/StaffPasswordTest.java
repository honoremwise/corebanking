package rw.corebanking;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.fasterxml.jackson.databind.JsonNode;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.mail.SimpleMailMessage;
import org.springframework.security.crypto.password.PasswordEncoder;
import rw.corebanking.common.ApiException;
import rw.corebanking.security.Role;
import rw.corebanking.staff.Staff;
import rw.corebanking.staff.StaffRepository;
import rw.corebanking.staff.StaffService;

/** Nobody but the person knows their password: new staff and resets get a link by email. */
class StaffPasswordTest extends BaseTest {

    private static final Pattern LINK = Pattern.compile("reset-password\\?token=([A-Za-z0-9_-]+)");

    @Autowired
    TestSupport.RecordingMailSender mail;
    @Autowired
    StaffRepository staff;
    @Autowired
    PasswordEncoder encoder;

    private String token(String address, String subject) throws InterruptedException {
        for (int i = 0; i < 100; i++) {
            for (SimpleMailMessage m : mail.sent) {
                if (m.getTo() != null && m.getTo()[0].equals(address) && m.getSubject().contains(subject)) {
                    Matcher match = LINK.matcher(m.getText());
                    if (match.find()) {
                        return match.group(1);
                    }
                }
            }
            Thread.sleep(50);
        }
        throw new AssertionError("no \"" + subject + "\" email to " + address);
    }

    @Test
    void aNewMemberOfStaffChoosesTheirOwnPasswordFromTheWelcomeEmail() throws Exception {
        Staff admin = newStaff(Role.ADMIN);
        String username = "t" + UUID.randomUUID().toString().substring(0, 8);
        String email = username + "@example.rw";
        JsonNode created = body(mvc.perform(post("/api/staff").with(as(admin)).with(csrf()).contentType(MediaType.APPLICATION_JSON)
                .content(write(Map.of("username", username, "full_name", "New Person", "email", email, "roles", List.of("TELLER")))))
                .andExpect(status().isCreated()).andExpect(jsonPath("$.must_change_password").value(true)).andReturn());

        String token = token(email, "Welcome to Nezal Corebanking");
        assertThat(mail.sent.stream().filter(m -> m.getTo()[0].equals(email)).findFirst().orElseThrow().getText()).contains(username);
        mvc.perform(post("/api/auth/reset").with(csrf()).contentType(MediaType.APPLICATION_JSON)
                .content(write(Map.of("token", token, "new_password", "my very own password")))).andExpect(status().isOk());
        Staff s = staff.byId(UUID.fromString(created.get("id").asText())).orElseThrow();
        assertThat(encoder.matches("my very own password", s.passwordHash())).isTrue();
        assertThat(s.mustChangePassword()).isFalse();
        assertThat(s.mfaEnabled()).isFalse();  // the authenticator is registered at the first sign-in
    }

    @Test
    void anAdministratorSendsAResetLinkButNeverSetsThePassword() throws Exception {
        Staff admin = newStaff(Role.ADMIN);
        Staff teller = newStaff(Role.TELLER);
        String email = teller.username() + "@example.rw";
        mvc.perform(post("/api/staff/" + teller.id() + "/send-password-link").with(as(admin)).with(csrf()))
                .andExpect(status().isUnprocessableEntity()).andExpect(jsonPath("$.code").value("email_required"));
        mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put("/api/staff/" + teller.id())
                .with(as(admin)).with(csrf()).contentType(MediaType.APPLICATION_JSON)
                .content(write(Map.of("full_name", teller.fullName(), "email", email, "roles", List.of("TELLER"))))).andExpect(status().isOk());
        mvc.perform(post("/api/staff/" + teller.id() + "/send-password-link").with(as(admin)).with(csrf())).andExpect(status().isOk());
        String token = token(email, "Reset your Nezal Corebanking password");
        mvc.perform(post("/api/auth/reset").with(csrf()).contentType(MediaType.APPLICATION_JSON)
                .content(write(Map.of("token", token, "new_password", "only the teller knows")))).andExpect(status().isOk());
        assertThat(encoder.matches("only the teller knows", staff.byId(teller.id()).orElseThrow().passwordHash())).isTrue();

        mvc.perform(post("/api/staff/" + admin.id() + "/send-password-link").with(as(admin)).with(csrf()))
                .andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("own_account"));
        mvc.perform(post("/api/staff/" + teller.id() + "/reset-password").with(as(admin)).with(csrf()).contentType(MediaType.APPLICATION_JSON)
                .content(write(Map.of("one_time_password", "an admin's choice here")))).andExpect(status().is4xxClientError());
    }

    @Test
    void staffAddressesCanBeKeptToTheBanksDomain() {
        StaffService.checkEmailDomain("aline@bank.rw", "bank.rw");
        StaffService.checkEmailDomain("anyone@gmail.com", "");
        assertThatThrownBy(() -> StaffService.checkEmailDomain("aline@gmail.com", "bank.rw"))
                .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.code()).isEqualTo("email_domain"));
        assertThatThrownBy(() -> StaffService.checkEmailDomain("aline@evilbank.rw", "bank.rw")).isInstanceOf(ApiException.class);
    }
}
