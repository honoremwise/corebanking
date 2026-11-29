package rw.corebanking.audit;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.Map;
import java.util.UUID;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Service;
import rw.corebanking.security.ClientIp;
import rw.corebanking.security.StaffPrincipal;

/**
 * Records who did what, when and from where. Written in the same transaction as the change it describes; the
 * database refuses to change or delete its rows.
 */
@Service
public class AuditService {

    private final NamedParameterJdbcTemplate jdbc;
    private final ObjectMapper json;

    public AuditService(NamedParameterJdbcTemplate jdbc, ObjectMapper json) {
        this.jdbc = jdbc;
        this.json = json;
    }

    /** By the signed-in member of staff. */
    public void record(String action, String entity, Object entityId, Map<String, ?> details) {
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        if (auth != null && auth.getPrincipal() instanceof StaffPrincipal staff) {
            record(staff.id(), staff.username(), action, entity, entityId, details);
        } else {
            record(null, null, action, entity, entityId, details);
        }
    }

    /** By someone named (e.g. while signing in, before the session holds them). */
    public void record(UUID staffId, String username, String action, String entity, Object entityId, Map<String, ?> details) {
        String detailsJson;
        try {
            detailsJson = json.writeValueAsString(details == null ? Map.of() : details);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
        jdbc.update("""
                INSERT INTO audit_log (staff_id, username, action, entity, entity_id, details, ip)
                VALUES (:staffId, :username, :action, :entity, :entityId, CAST(:details AS jsonb), :ip)
                """, new MapSqlParameterSource()
                .addValue("staffId", staffId)
                .addValue("username", username)
                .addValue("action", action)
                .addValue("entity", entity)
                .addValue("entityId", entityId == null ? null : entityId.toString())
                .addValue("details", detailsJson)
                .addValue("ip", ClientIp.current()));
    }
}
