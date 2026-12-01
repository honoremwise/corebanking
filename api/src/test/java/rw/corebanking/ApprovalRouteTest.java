package rw.corebanking;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.fasterxml.jackson.databind.JsonNode;
import java.math.BigDecimal;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import rw.corebanking.security.Role;
import rw.corebanking.staff.Staff;

/** Approval routes: several levels, chosen by amount and by the branch asking, with only some roles allowed to submit. */
class ApprovalRouteTest extends AccountTestSupport {

    BigDecimal limitBefore;
    UUID branch;

    @AfterEach
    void tidy() {
        if (branch != null) {
            jdbc.update("UPDATE approval_routes SET active = false WHERE branch_id = :b", Map.of("b", branch));
        }
        if (limitBefore != null) {
            jdbc.update("UPDATE bank_limits SET transfer_authorise_above = :l", Map.of("l", limitBefore));
        }
    }

    Staff staffIn(UUID branchId, String... roles) {
        String username = "r" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        return staffService.create(username, "Test " + username, null, branchId, Set.of(roles), PASSWORD, false, "test");
    }

    JsonNode route(Staff admin, Map<String, Object> r) throws Exception {
        return ok(postAs(admin, "/api/approval-routes", r));
    }

    String transfer(Staff by, String from, String to, String amount) throws Exception {
        return ok(postAs(by, "/api/transfers", Map.of("from_account_id", from, "to_account_id", to, "amount", amount)))
                .get("approval_id").asText();
    }

    JsonNode approval(Staff me, String id) throws Exception {
        for (JsonNode a : ok(mvc.perform(get("/api/approvals").with(as(me))))) {
            if (a.get("id").asText().equals(id)) {
                return a;
            }
        }
        throw new AssertionError("approval not listed");
    }

    @Test
    void requestsFollowTheirRouteLevelByLevel() throws Exception {
        String head = "HEADFIN" + suffix;
        jdbc.update("INSERT INTO roles (code, name) VALUES (:c, 'Head of Finance')", Map.of("c", head));
        branch = UUID.randomUUID();
        jdbc.update("INSERT INTO branches (id, code, name) VALUES (:id, :code, 'Route branch')", new MapSqlParameterSource()
                .addValue("id", branch).addValue("code", "R" + ThreadLocalRandom.current().nextInt(100000, 999999)));
        Staff admin = newStaff(Role.ADMIN);
        Staff admin2 = newStaff(Role.ADMIN);
        Staff clerk = staffIn(branch, "CUSTOMER_SERVICE");
        Staff branchManager = newStaff(Role.BRANCH_MANAGER);
        Staff headOfFinance = staffIn(null, head);
        Staff both = staffIn(null, "BRANCH_MANAGER", head);

        // Routes are set by one administrator and approved by another; role and route changes are never routed.
        postAs(admin, "/api/approval-routes", Map.of("kind", "ROLE_CHANGE", "name", "x", "steps", List.of("ADMIN")))
                .andExpect(jsonPath("$.code").value("unknown_kind"));
        postAs(admin, "/api/approval-routes", Map.of("kind", "TRANSFER", "name", "x", "steps", List.of("NO_SUCH_ROLE")))
                .andExpect(jsonPath("$.code").value("unknown_role"));
        postAs(clerk, "/api/approval-routes", Map.of("kind", "TRANSFER", "name", "x", "steps", List.of(head)))
                .andExpect(status().isForbidden());
        Map<String, Object> small = new HashMap<>(Map.of("kind", "TRANSFER", "name", "Branch transfers up to 1M", "branch_id", branch.toString(),
                "max_amount", "1000000", "steps", List.of("BRANCH_MANAGER")));
        JsonNode r1 = route(admin, small);
        postAs(admin, "/api/approvals/" + r1.get("approval_id").asText() + "/approve", Map.of()).andExpect(status().isConflict());
        approve(admin2, r1);
        approve(admin2, route(admin, new HashMap<>(Map.of("kind", "TRANSFER", "name", "Branch transfers 1M to 5M", "branch_id",
                branch.toString(), "min_amount", "1000000.01", "max_amount", "5000000", "steps", List.of("BRANCH_MANAGER", head)))));
        approve(admin2, route(admin, new HashMap<>(Map.of("kind", "TRANSFER", "name", "Branch transfers above 5M", "branch_id",
                branch.toString(), "min_amount", "5000000.01", "submit_roles", List.of(head), "steps", List.of(head)))));
        assertThat(ok(mvc.perform(get("/api/approval-routes").with(as(admin2)))).size()).isGreaterThanOrEqualTo(3);

        products();
        String c = customer();
        String from = open(c, "CUR-" + suffix, Map.of());
        String to = open(c, "SAV-" + suffix, Map.of());
        cashIn(from, "10000000");
        limitBefore = jdbc.queryForObject("SELECT transfer_authorise_above FROM bank_limits", Map.of(), BigDecimal.class);
        jdbc.update("UPDATE bank_limits SET transfer_authorise_above = 10000", Map.of());

        // Up to 1M: one level, the branch manager.
        String a = transfer(clerk, from, to, "20000");
        postAs(headOfFinance, "/api/approvals/" + a + "/approve", Map.of()).andExpect(jsonPath("$.code").value("not_your_level"));
        approve(branchManager, Map.of("approval_id", a));
        assertThat(new BigDecimal(balance(to))).isEqualByComparingTo("20000");

        // 2M: the branch manager, then the Head of Finance; nothing moves until the last level.
        String b = transfer(clerk, from, to, "2000000");
        JsonNode pending = approval(branchManager, b);
        assertThat(pending.get("steps")).hasSize(2);
        assertThat(pending.get("can_decide").asBoolean()).isTrue();
        assertThat(approval(headOfFinance, b).get("can_decide").asBoolean()).isFalse();
        approve(branchManager, Map.of("approval_id", b));
        JsonNode half = approval(headOfFinance, b);
        assertThat(half.get("status").asText()).isEqualTo("PENDING");
        assertThat(half.get("level").asInt()).isEqualTo(1);
        assertThat(half.get("decisions")).hasSize(1);
        assertThat(half.get("can_decide").asBoolean()).isTrue();
        assertThat(new BigDecimal(balance(to))).isEqualByComparingTo("20000");
        postAs(branchManager, "/api/approvals/" + b + "/approve", Map.of()).andExpect(status().isForbidden());
        approve(headOfFinance, Map.of("approval_id", b));
        assertThat(new BigDecimal(balance(to))).isEqualByComparingTo("2020000");

        // One person holding both roles approves one level only.
        String d = transfer(clerk, from, to, "1500000");
        approve(both, Map.of("approval_id", d));
        postAs(both, "/api/approvals/" + d + "/approve", Map.of()).andExpect(jsonPath("$.code").value("already_approved_a_level"));
        assertThat(approval(both, d).get("can_decide").asBoolean()).isFalse();

        // Above 5M only the Head of Finance may submit: the clerk is refused.
        postAs(clerk, "/api/transfers", Map.of("from_account_id", from, "to_account_id", to, "amount", "6000000"))
                .andExpect(jsonPath("$.code").value("not_allowed_to_submit"));

        // Staff of other branches are not on these routes: one level, as before.
        String e = transfer(officer, from, to, "2000000");
        assertThat(approval(manager, e).get("steps")).isEmpty();
        approve(manager, Map.of("approval_id", e));
    }

    void approve(Staff checker, Map<String, String> asked) throws Exception {
        ok(postAs(checker, "/api/approvals/" + asked.get("approval_id") + "/approve", Map.of()));
    }
}
