package rw.corebanking;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import rw.corebanking.cli.Commands;
import rw.corebanking.security.Role;
import rw.corebanking.staff.Staff;

/** The demo customers pass every check that real ones do, and seeding again adds nothing. */
class SeedDemoTest extends BaseTest {

    @Autowired
    Commands commands;
    @Autowired
    NamedParameterJdbcTemplate jdbc;

    @Test
    void demoCustomersAreOpenedOnceAndMostlyApproved() {
        UUID branch = UUID.randomUUID();
        jdbc.update("INSERT INTO branches (id, code, name) VALUES (:id, 'SEED', 'Seed branch')", new MapSqlParameterSource().addValue("id", branch));
        Staff officer = staffService.create("customer.service", "Demo officer", null, branch, EnumSet.of(Role.CUSTOMER_SERVICE), PASSWORD, false, "test");
        staffService.create("compliance", "Demo compliance", null, branch, EnumSet.of(Role.COMPLIANCE), PASSWORD, false, "test");

        assertThat(commands.seedCustomers()).isEqualTo(6);
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT display_name, status, risk_rating FROM customers WHERE created_by = :id ORDER BY number", Map.of("id", officer.id()));
        assertThat(rows).extracting(r -> r.get("status")).containsExactly("ACTIVE", "ACTIVE", "ACTIVE", "PENDING", "ACTIVE", "PENDING");
        assertThat(rows).extracting(r -> r.get("risk_rating")).containsExactly("LOW", "MEDIUM", "MEDIUM", "HIGH", "MEDIUM", "MEDIUM");
        assertThat(commands.seedCustomers()).isZero();
    }
}
