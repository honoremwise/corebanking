package rw.corebanking.approval;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.OffsetDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Collectors;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import rw.corebanking.audit.AuditService;
import rw.corebanking.common.ApiException;
import rw.corebanking.security.StaffPrincipal;

/**
 * Maker-checker. A change waits until someone else with the right role approves it; approving carries it out in
 * the same transaction, so a change that no longer passes its checks stays waiting (and can be rejected).
 */
@Service
public class ApprovalService {

    private final NamedParameterJdbcTemplate jdbc;
    private final ObjectMapper json;
    private final AuditService audit;
    private final Map<String, ApprovalHandler> handlers;
    private final ApprovalRoutes routes;

    public ApprovalService(NamedParameterJdbcTemplate jdbc, ObjectMapper json, AuditService audit, List<ApprovalHandler> handlers,
                           ApprovalRoutes routes) {
        this.jdbc = jdbc;
        this.routes = routes;
        this.json = json;
        this.audit = audit;
        this.handlers = handlers.stream().collect(Collectors.toMap(ApprovalHandler::kind, Function.identity()));
    }

    public record Approval(UUID id, String kind, String summary, JsonNode payload, String status, UUID makerId,
                           String makerName, OffsetDateTime createdAt, String checkerName, OffsetDateTime decidedAt,
                           String reason, String resultRef, boolean canDecide, boolean mine, List<String> steps, int level,
                           List<Map<String, Object>> decisions) {}

    @Transactional
    public UUID create(String kind, String summary, Object payload, StaffPrincipal maker) {
        if (!handlers.containsKey(kind)) {
            throw new IllegalArgumentException("No handler for " + kind);
        }
        UUID id = UUID.randomUUID();
        String text = write(payload);
        ApprovalRoutes.Chosen route = routes.choose(kind, read(text), maker);
        jdbc.update("""
                INSERT INTO approvals (id, kind, summary, payload, maker_id, maker_name, route_id, steps, amount, branch_id)
                VALUES (:id, :kind, :summary, CAST(:payload AS jsonb), :maker, :makerName, :route, string_to_array(CAST(:steps AS text), ','),
                        :amount, :branch)
                """, new MapSqlParameterSource().addValue("id", id).addValue("kind", kind).addValue("summary", summary)
                .addValue("payload", text).addValue("maker", maker.id()).addValue("makerName", maker.fullName())
                .addValue("route", route == null ? null : route.routeId()).addValue("steps", route == null ? null : String.join(",", route.steps()))
                .addValue("amount", route == null ? routes.amount(read(text)) : route.amount()).addValue("branch", maker.branchId()));
        Map<String, Object> details = new LinkedHashMap<>();
        details.put("kind", kind);
        details.put("summary", summary);
        if (route != null) {
            details.put("route", String.join(" → ", route.steps()));
        }
        audit.record("approval.requested", "approval", id, details);
        return id;
    }

    /** The RWF size of a posted entry, for requests about one (reversals), so routes by amount apply to them. */
    public String entryAmount(String ref) {
        return routes.entryAmount(ref).toPlainString();
    }

    public List<Approval> list(String status, StaffPrincipal me) {
        return query("(CAST(:status AS text) IS NULL OR a.status = :status) ORDER BY a.created_at DESC LIMIT 200",
                new MapSqlParameterSource().addValue("status", status), me);
    }

    private List<Approval> query(String where, MapSqlParameterSource params, StaffPrincipal me) {
        return jdbc.query("""
                SELECT a.*, array_to_string(a.steps, ',') AS step_list,
                       (SELECT json_agg(json_build_object('level', d.level, 'role', d.role, 'checker_id', d.checker_id, 'checker_name', d.checker_name,
                                                          'decided_at', d.decided_at) ORDER BY d.level)
                        FROM approval_decisions d WHERE d.approval_id = a.id)::text AS decisions
                FROM approvals a WHERE
                """ + where, params, (rs, i) -> {
            String kind = rs.getString("kind");
            UUID maker = rs.getObject("maker_id", UUID.class);
            boolean pending = "PENDING".equals(rs.getString("status"));
            String stepList = rs.getString("step_list");
            List<String> steps = stepList == null || stepList.isEmpty() ? List.of() : List.of(stepList.split(","));
            List<Map<String, Object>> decisions = decisions(rs.getString("decisions"));
            int level = rs.getInt("level");
            return new Approval(rs.getObject("id", UUID.class), kind, rs.getString("summary"), read(rs.getString("payload")),
                    rs.getString("status"), maker, rs.getString("maker_name"), rs.getObject("created_at", OffsetDateTime.class),
                    rs.getString("checker_name"), rs.getObject("decided_at", OffsetDateTime.class), rs.getString("reason"),
                    rs.getString("result_ref"), pending && canDecide(kind, maker, steps, level, decisions, me), maker.equals(me.id()),
                    steps, level, decisions);
        });
    }

    @SuppressWarnings("unchecked")
    private List<Map<String, Object>> decisions(String text) {
        if (text == null) {
            return List.of();
        }
        try {
            return json.readValue(text, List.class);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
    }

    @Transactional
    public Approval approve(UUID id, StaffPrincipal checker) {
        Row row = lock(id);
        ApprovalHandler handler = handlers.get(row.kind());
        if (row.makerId().equals(checker.id())) {
            throw ApiException.conflict("own_request");
        }
        if (!row.steps().isEmpty()) {
            String role = row.steps().get(row.level());
            if (!checker.roles().contains(role)) {
                throw new ApiException(HttpStatus.FORBIDDEN, "not_your_level");
            }
            Integer before = jdbc.queryForObject("SELECT count(*) FROM approval_decisions WHERE approval_id = :id AND checker_id = :c",
                    Map.of("id", id, "c", checker.id()), Integer.class);
            if (before != null && before > 0) {
                throw ApiException.conflict("already_approved_a_level");
            }
            if (row.level() < row.steps().size() - 1) {
                jdbc.update("""
                        INSERT INTO approval_decisions (approval_id, level, checker_id, checker_name, role) VALUES (:id, :l, :c, :n, :r)
                        """, new MapSqlParameterSource().addValue("id", id).addValue("l", row.level()).addValue("c", checker.id())
                        .addValue("n", checker.fullName()).addValue("r", role));
                jdbc.update("UPDATE approvals SET level = level + 1 WHERE id = :id", Map.of("id", id));
                audit.record("approval.level_approved", "approval", id, Map.of("kind", row.kind(), "level", row.level() + 1, "role", role));
                return get(id, checker);
            }
        } else if (!checker.can(handler.permission())) {
            throw new ApiException(HttpStatus.FORBIDDEN, "forbidden");
        }
        String result = handler.apply(read(row.payload()), row.makerId(), checker);
        jdbc.update("""
                UPDATE approvals SET status = 'APPROVED', checker_id = :checker, checker_name = :name, decided_at = now(),
                       result_ref = :result WHERE id = :id
                """, new MapSqlParameterSource().addValue("id", id).addValue("checker", checker.id())
                .addValue("name", checker.fullName()).addValue("result", result));
        Map<String, Object> details = new LinkedHashMap<>();
        details.put("kind", row.kind());
        details.put("result", result);
        audit.record("approval.approved", "approval", id, details);
        return get(id, checker);
    }

    /** Rejected by a checker, or withdrawn (cancelled) by the person who asked. */
    @Transactional
    public Approval reject(UUID id, String reason, StaffPrincipal by) {
        Row row = lock(id);
        boolean withdraw = row.makerId().equals(by.id());
        boolean allowed = row.steps().isEmpty() ? by.can(handlers.get(row.kind()).permission()) : by.roles().contains(row.steps().get(row.level()));
        if (!withdraw && !allowed) {
            throw new ApiException(HttpStatus.FORBIDDEN, "forbidden");
        }
        if (!withdraw && (reason == null || reason.isBlank())) {
            throw ApiException.invalid("reason_required", "reason");
        }
        jdbc.update("""
                UPDATE approvals SET status = :status, checker_id = :checker, checker_name = :name, decided_at = now(),
                       reason = :reason WHERE id = :id
                """, new MapSqlParameterSource().addValue("id", id).addValue("status", withdraw ? "CANCELLED" : "REJECTED")
                .addValue("checker", withdraw ? null : by.id()).addValue("name", by.fullName())
                .addValue("reason", reason == null || reason.isBlank() ? null : reason.trim()));
        handlers.get(row.kind()).rejected(read(row.payload()), reason == null ? null : reason.trim(), withdraw);
        audit.record(withdraw ? "approval.cancelled" : "approval.rejected", "approval", id, Map.of("kind", row.kind()));
        return get(id, by);
    }

    public Approval get(UUID id, StaffPrincipal me) {
        return query("a.id = :id", new MapSqlParameterSource("id", id), me).stream().findFirst().orElseThrow(ApiException::notFound);
    }

    private boolean canDecide(String kind, UUID maker, List<String> steps, int level, List<Map<String, Object>> decisions, StaffPrincipal me) {
        ApprovalHandler handler = handlers.get(kind);
        if (handler == null || maker.equals(me.id())) {
            return false;
        }
        if (steps.isEmpty()) {
            return me.can(handler.permission());
        }
        return level < steps.size() && me.roles().contains(steps.get(level))
                && decisions.stream().noneMatch(d -> me.id().toString().equals(String.valueOf(d.get("checker_id"))));
    }

    private record Row(String kind, UUID makerId, String payload, List<String> steps, int level) {}

    private Row lock(UUID id) {
        List<Row> rows = jdbc.query("""
                SELECT kind, maker_id, payload::text AS payload, status, array_to_string(steps, ',') AS step_list, level
                FROM approvals WHERE id = :id FOR UPDATE
                """, Map.of("id", id), (rs, i) -> {
                    if (!"PENDING".equals(rs.getString("status"))) {
                        throw ApiException.conflict("already_decided");
                    }
                    String s = rs.getString("step_list");
                    return new Row(rs.getString("kind"), rs.getObject("maker_id", UUID.class), rs.getString("payload"),
                            s == null || s.isEmpty() ? List.of() : List.of(s.split(",")), rs.getInt("level"));
                });
        if (rows.isEmpty()) {
            throw ApiException.notFound();
        }
        return rows.get(0);
    }

    private String write(Object payload) {
        try {
            return json.writeValueAsString(payload);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
    }

    private JsonNode read(String text) {
        try {
            return json.readTree(text);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
    }
}
