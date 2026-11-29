package rw.corebanking;

import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import rw.corebanking.security.Role;
import rw.corebanking.staff.Staff;

class AdminTest extends BaseTest {

    @Test
    void administratorsManageStaffButNotTheirOwnAccess() throws Exception {
        Staff admin = newStaff(Role.ADMIN);
        Staff finance = newStaff(Role.FINANCE);
        Staff auditor = newStaff(Role.AUDITOR);
        Map<String, Object> person = new HashMap<>();
        person.put("username", "new.teller");
        person.put("full_name", "New Teller");
        person.put("roles", List.of("TELLER"));
        person.put("one_time_password", "short");
        mvc.perform(post("/api/staff").with(as(admin)).with(csrf()).contentType(MediaType.APPLICATION_JSON).content(write(person)))
                .andExpect(status().isUnprocessableEntity()).andExpect(jsonPath("$.code").value("password_too_short"));
        person.put("one_time_password", "a one-time passphrase");
        mvc.perform(post("/api/staff").with(as(admin)).with(csrf()).contentType(MediaType.APPLICATION_JSON).content(write(person)))
                .andExpect(status().isCreated()).andExpect(jsonPath("$.must_change_password").value(true))
                .andExpect(jsonPath("$.mfa_enabled").value(false));
        mvc.perform(post("/api/staff").with(as(admin)).with(csrf()).contentType(MediaType.APPLICATION_JSON).content(write(person)))
                .andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("already_exists"));
        mvc.perform(get("/api/staff").with(as(finance))).andExpect(status().isForbidden());

        Map<String, Object> change = Map.of("full_name", admin.fullName(), "roles", List.of("ADMIN", "FINANCE"));
        mvc.perform(put("/api/staff/" + admin.id()).with(as(admin)).with(csrf()).contentType(MediaType.APPLICATION_JSON).content(write(change)))
                .andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("own_roles"));

        mvc.perform(get("/api/audit").param("entity", "staff").with(as(auditor))).andExpect(status().isOk())
                .andExpect(jsonPath("$.items[0].action").exists());
        mvc.perform(get("/api/audit").with(as(finance))).andExpect(status().isForbidden());
    }

    @Test
    void operationsClosesTheBusinessDayButNeverOpensAFutureOne() throws Exception {
        Staff ops = newStaff(Role.OPERATIONS);
        Staff finance = newStaff(Role.FINANCE);
        String today = body(mvc.perform(get("/api/business-date").with(as(ops))).andReturn()).get("date").asText();
        mvc.perform(post("/api/business-date/close").with(as(finance)).with(csrf())).andExpect(status().isForbidden());
        if (java.time.LocalDate.parse(today).isEqual(java.time.LocalDate.now(clock))) {
            mvc.perform(post("/api/business-date/close").with(as(ops)).with(csrf()))
                    .andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("next_day_not_reached"));
            clock.advance(Duration.ofDays(1));
        }
        mvc.perform(post("/api/business-date/close").with(as(ops)).with(csrf())).andExpect(status().isOk())
                .andExpect(jsonPath("$.date").value(java.time.LocalDate.parse(today).plusDays(1).toString()));
    }
}
