package rw.corebanking.audit;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/audit")
public class AuditController {

    private static final int PAGE = 100;
    private final NamedParameterJdbcTemplate jdbc;
    private final ObjectMapper json;

    public AuditController(NamedParameterJdbcTemplate jdbc, ObjectMapper json) {
        this.jdbc = jdbc;
        this.json = json;
    }

    public record Line(long id, OffsetDateTime at, String username, String action, String entity, String entityId,
                       JsonNode details, String ip) {}

    /** The newest first; filtered by who, what kind of record, or one record. */
    @GetMapping
    @PreAuthorize("hasAnyRole('ADMIN', 'AUDITOR')")
    public Map<String, Object> list(@RequestParam(required = false) String username,
                                    @RequestParam(required = false) String entity,
                                    @RequestParam(required = false) String entityId,
                                    @RequestParam(defaultValue = "1") int page) {
        int p = Math.max(page, 1);
        List<Line> lines = jdbc.query("""
                SELECT id, at, username, action, entity, entity_id, details::text AS details, ip FROM audit_log
                WHERE (CAST(:username AS text) IS NULL OR username = :username)
                  AND (CAST(:entity AS text) IS NULL OR entity = :entity)
                  AND (CAST(:entityId AS text) IS NULL OR entity_id = :entityId)
                ORDER BY id DESC LIMIT :limit OFFSET :offset
                """, new MapSqlParameterSource()
                .addValue("username", blank(username)).addValue("entity", blank(entity)).addValue("entityId", blank(entityId))
                .addValue("limit", PAGE + 1).addValue("offset", (p - 1) * PAGE),
                (rs, i) -> new Line(rs.getLong("id"), rs.getObject("at", OffsetDateTime.class), rs.getString("username"),
                        rs.getString("action"), rs.getString("entity"), rs.getString("entity_id"),
                        read(rs.getString("details")), rs.getString("ip")));
        boolean more = lines.size() > PAGE;
        return Map.of("items", more ? lines.subList(0, PAGE) : lines, "page", p, "more", more);
    }

    private JsonNode read(String text) {
        try {
            return json.readTree(text);
        } catch (Exception e) {
            return json.createObjectNode();
        }
    }

    private static String blank(String value) {
        return value == null || value.isBlank() ? null : value.trim();
    }
}
