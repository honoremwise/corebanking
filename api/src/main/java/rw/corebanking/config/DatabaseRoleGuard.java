package rw.corebanking.config;

import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Component;

/**
 * Refuses to serve when the application's database login could rewrite history: change or remove journal or audit
 * rows, or alter those tables (as their owner or a superuser could). The append-only triggers only protect the
 * ledger if the application cannot switch them off.
 */
@Component
public class DatabaseRoleGuard {

    private static final Logger log = LoggerFactory.getLogger(DatabaseRoleGuard.class);

    private final NamedParameterJdbcTemplate jdbc;
    private final CoreProperties props;

    public DatabaseRoleGuard(NamedParameterJdbcTemplate jdbc, CoreProperties props) {
        this.jdbc = jdbc;
        this.props = props;
    }

    /** True when the current login can change history (owners and superusers hold every privilege). */
    public boolean canRewriteHistory() {
        Boolean can = jdbc.queryForObject("""
                SELECT bool_or(has_table_privilege(t, p)) FROM unnest(ARRAY['journal_entries', 'journal_lines', 'audit_log']) t,
                       unnest(ARRAY['UPDATE', 'DELETE', 'TRUNCATE', 'TRIGGER']) p
                """, Map.of(), Boolean.class);
        return Boolean.TRUE.equals(can);
    }

    @EventListener(ApplicationReadyEvent.class)
    public void check() {
        if (!canRewriteHistory()) {
            return;
        }
        String user = jdbc.queryForObject("SELECT current_user", Map.of(), String.class);
        if (props.allowOwnerLogin()) {
            log.warn("The database login {} can change or delete journal and audit rows. Allowed only because "
                    + "CORE_ALLOW_OWNER_LOGIN=true: never do this with real money.", user);
            return;
        }
        throw new IllegalStateException("The database login " + user + " can change or delete journal and audit rows. "
                + "Sign in as the application's own role (CORE_DB_USER, corebanking_app by default), or set "
                + "CORE_ALLOW_OWNER_LOGIN=true for development only.");
    }
}
