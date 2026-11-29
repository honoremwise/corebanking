package rw.corebanking;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import rw.corebanking.calendar.BusinessDateService;
import rw.corebanking.common.ApiException;
import rw.corebanking.config.DatabaseRoleGuard;
import rw.corebanking.ledger.LedgerService;
import rw.corebanking.security.Role;
import rw.corebanking.staff.Staff;

/** The protections around the ledger: the database login, back-valued entries, and who may hold which roles. */
class SafeguardsTest extends BaseTest {

    @Autowired
    NamedParameterJdbcTemplate jdbc;
    @Autowired
    DatabaseRoleGuard guard;
    @Autowired
    BusinessDateService days;
    @Autowired
    LedgerService ledger;

    @Test
    void theServerSignsInWithALoginThatCannotRewriteHistory() {
        assertThat(guard.canRewriteHistory()).isFalse();
        assertThatThrownBy(() -> jdbc.update("ALTER TABLE journal_lines DISABLE TRIGGER journal_lines_append_only", Map.of()))
                .rootCause().hasMessageContaining("must be owner");
        assertThatThrownBy(() -> jdbc.update("TRUNCATE audit_log", Map.of())).rootCause().hasMessageContaining("permission denied");
    }

    @Test
    void aValueDateGoesBackThirtyDaysAtMost() {
        Staff maker = newStaff(Role.FINANCE);
        Staff checker = newStaff(Role.FINANCE);
        LocalDate today = days.current().date();
        UUID other = jdbc.queryForObject("SELECT id FROM gl_accounts WHERE code = '1600'", Map.of(), UUID.class);
        UUID liability = jdbc.queryForObject("SELECT id FROM gl_accounts WHERE code = '2400'", Map.of(), UUID.class);
        List<LedgerService.Line> lines = List.of(new LedgerService.Line(other, new BigDecimal("5"), null, null),
                new LedgerService.Line(liability, null, new BigDecimal("5"), null));

        assertThat(ledger.post(new LedgerService.Posting("Thirty days back", "MANUAL", today.minusDays(30), null,
                maker.id(), checker.id(), null, lines)).valueDate()).isEqualTo(today.minusDays(30));
        assertThatThrownBy(() -> ledger.post(new LedgerService.Posting("Thirty-one days back", "MANUAL", today.minusDays(31),
                null, maker.id(), checker.id(), null, lines)))
                .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.code()).isEqualTo("value_date_too_old"));
        assertThatThrownBy(() -> ledger.check(new LedgerService.Posting("Checked when requested too", "MANUAL",
                today.minusDays(31), null, maker.id(), null, null, lines)))
                .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.code()).isEqualTo("value_date_too_old"));
    }

    @Test
    void administratorsAndAuditorsHoldNoOtherRole() {
        assertThatThrownBy(() -> newStaff(Role.ADMIN, Role.FINANCE))
                .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.code()).isEqualTo("role_conflict"));
        assertThatThrownBy(() -> newStaff(Role.AUDITOR, Role.FINANCE))
                .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.code()).isEqualTo("role_conflict"));

        Staff admin = newStaff(Role.ADMIN);
        Staff finance = newStaff(Role.FINANCE);
        assertThatThrownBy(() -> staffService.update(admin.principal(), finance.id(), finance.fullName(), null, null,
                EnumSet.of(Role.FINANCE, Role.ADMIN)))
                .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.code()).isEqualTo("role_conflict"));
        assertThat(newStaff(Role.FINANCE, Role.OPERATIONS).roles()).containsExactlyInAnyOrder(Role.FINANCE, Role.OPERATIONS);
    }
}
