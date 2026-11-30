package rw.corebanking;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.fasterxml.jackson.databind.JsonNode;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import rw.corebanking.security.Role;
import rw.corebanking.staff.Staff;

/** Roles built from permissions: created and changed by one administrator, approved by another, and applied at once. */
class RoleTest extends AccountTestSupport {

    @org.springframework.beans.factory.annotation.Autowired
    rw.corebanking.staff.StaffRepository staff;

    List<String> permissionsOf(String role, Staff admin) throws Exception {
        for (JsonNode r : ok(mvc.perform(get("/api/roles").with(as(admin))))) {
            if (r.get("code").asText().equals(role)) {
                List<String> out = new ArrayList<>();
                r.get("permissions").forEach(p -> out.add(p.asText()));
                return out;
            }
        }
        return null;
    }

    @Test
    void builtInRolesKeepTheirAccessAndAdministratorsBuildNewOnes() throws Exception {
        Staff admin = newStaff(Role.ADMIN);
        Staff admin2 = newStaff(Role.ADMIN);
        List<String> codes = new ArrayList<>();
        ok(mvc.perform(get("/api/permissions").with(as(admin)))).forEach(p -> codes.add(p.get("code").asText()));
        assertThat(codes).contains("loan.apply", "teller.cash", "approve.LOAN_APPROVAL", "approve.ROLE_CHANGE");
        assertThat(permissionsOf("TELLER", admin)).contains("teller.cash", "account.view").doesNotContain("teller.vault");
        assertThat(permissionsOf("CREDIT_MANAGER", admin)).contains("approve.LOAN_APPROVAL", "loan.write_off");

        String code = "BRANCH_OFFICER_" + suffix.toUpperCase().replace('-', '_');
        List<String> perms = List.of("customer.view", "account.view", "account.transfer");
        postAs(admin, "/api/roles", Map.of("code", code, "name", "Bad", "permissions", List.of("account.transfer", "staff.manage")))
                .andExpect(jsonPath("$.code").value("role_conflict"));
        postAs(admin, "/api/roles", Map.of("code", code, "name", "Bad", "permissions", List.of("no.such"))).andExpect(jsonPath("$.code").value("unknown_permission"));
        JsonNode asked = ok(postAs(admin, "/api/roles", Map.of("code", code, "name", "Branch officer", "permissions", perms)));
        postAs(admin, "/api/approvals/" + asked.get("approval_id").asText() + "/approve", Map.of()).andExpect(jsonPath("$.code").value("own_request"));
        approve(admin2, asked);
        assertThat(permissionsOf(code, admin)).containsExactlyInAnyOrderElementsOf(perms);

        products();
        String c = customer();
        String from = open(c, "CUR-" + suffix, Map.of());
        String to = open(c, "SAV-" + suffix, Map.of());
        cashIn(from, "10000");
        Staff officer2 = staffService.create("ro" + suffix.replace("-", ""), "Branch officer", null, null, Set.of(code), PASSWORD, false, "test");
        ok(postAs(officer2, "/api/transfers", Map.of("from_account_id", from, "to_account_id", to, "amount", "1000")));
        postAs(officer2, "/api/loans", Map.of()).andExpect(status().isForbidden());

        JsonNode change = ok(mvc.perform(put("/api/roles/" + code).with(as(admin)).with(csrf()).contentType(MediaType.APPLICATION_JSON)
                .content(write(Map.of("name", "Branch officer", "permissions", List.of("customer.view", "account.view"))))));
        approve(admin2, change);
        Staff fresh = staff.byId(officer2.id()).orElseThrow();
        assertThat(fresh.sessionVersion()).isGreaterThan(officer2.sessionVersion());   // signed out, to sign in with the new permissions
        postAs(fresh, "/api/transfers", Map.of("from_account_id", from, "to_account_id", to, "amount", "1000")).andExpect(status().isForbidden());

        mvc.perform(put("/api/roles/ADMIN").with(as(admin)).with(csrf()).contentType(MediaType.APPLICATION_JSON)
                        .content(write(Map.of("name", "Administrator", "permissions", List.of("staff.manage")))))
                .andExpect(jsonPath("$.code").value("admin_role_needs"));
        assertThat(newStaff(Role.CUSTOMER_SERVICE).principal().can("account.open")).isTrue();
    }
}
