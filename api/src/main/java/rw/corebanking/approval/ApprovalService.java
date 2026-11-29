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

    public ApprovalService(NamedParameterJdbcTemplate jdbc, ObjectMapper json, AuditService audit, List<ApprovalHandler> handlers) {
        this.jdbc = jdbc;
        this.json = json;
        this.audit = audit;
        this.handlers = handlers.stream().collect(Collectors.toMap(ApprovalHandler::kind, Function.identity()));
    }

    public record Approval(UUID id, String kind, String summary, JsonNode payload, String status, UUID makerId,
                           String makerName, OffsetDateTime createdAt, String checkerName, OffsetDateTime decidedAt,
                           String reason, String resultRef, boolean canDecide, boolean mine) {}

    @Transactional
    public UUID create(String kind, String summary, Object payload, StaffPrincipal maker) {
        if (!handlers.containsKey(kind)) {
            throw new IllegalArgumentException("No handler for " + kind);
        }
        UUID id = UUID.randomUUID();
        jdbc.update("""
                INSERT INTO approvals (id, kind, summary, payload, maker_id, maker_name)
                VALUES (:id, :kind, :summary, CAST(:payload AS jsonb), :maker, :makerName)
                """, new MapSqlParameterSource().addValue("id", id).addValue("kind", kind).addValue("summary", summary)
                .addValue("payload", write(payload)).addValue("maker", maker.id()).addValue("makerName", maker.fullName()));
        audit.record("approval.requested", "approval", id, Map.of("kind", kind, "summary", summary));
        return id;
    }

    public List<Approval> list(String status, StaffPrincipal me) {
        return jdbc.query("""
                SELECT * FROM approvals WHERE (CAST(:status AS text) IS NULL OR status = :status)
                ORDER BY created_at DESC LIMIT 200
                """, new MapSqlParameterSource().addValue("status", status), (rs, i) -> {
            String kind = rs.getString("kind");
            UUID maker = rs.getObject("maker_id", UUID.class);
            boolean pending = "PENDING".equals(rs.getString("status"));
            return new Approval(rs.getObject("id", UUID.class), kind, rs.getString("summary"), read(rs.getString("payload")),
                    rs.getString("status"), maker, rs.getString("maker_name"), rs.getObject("created_at", OffsetDateTime.class),
                    rs.getString("checker_name"), rs.getObject("decided_at", OffsetDateTime.class), rs.getString("reason"),
                    rs.getString("result_ref"), pending && canDecide(kind, maker, me), maker.equals(me.id()));
        });
    }

    @Transactional
    public Approval approve(UUID id, StaffPrincipal checker) {
        Row row = lock(id);
        ApprovalHandler handler = handlers.get(row.kind());
        if (row.makerId().equals(checker.id())) {
            throw ApiException.conflict("own_request");
        }
        if (!checker.has(handler.checkerRole())) {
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
        if (!withdraw && !by.has(handlers.get(row.kind()).checkerRole())) {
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
        return list(null, me).stream().filter(a -> a.id().equals(id)).findFirst()
                .orElseGet(() -> jdbc.query("SELECT * FROM approvals WHERE id = :id", Map.of("id", id), (rs, i) -> new Approval(
                        rs.getObject("id", UUID.class), rs.getString("kind"), rs.getString("summary"), read(rs.getString("payload")),
                        rs.getString("status"), rs.getObject("maker_id", UUID.class), rs.getString("maker_name"),
                        rs.getObject("created_at", OffsetDateTime.class), rs.getString("checker_name"),
                        rs.getObject("decided_at", OffsetDateTime.class), rs.getString("reason"), rs.getString("result_ref"),
                        false, false)).stream().findFirst().orElseThrow(ApiException::notFound));
    }

    private boolean canDecide(String kind, UUID maker, StaffPrincipal me) {
        ApprovalHandler handler = handlers.get(kind);
        return handler != null && !maker.equals(me.id()) && me.has(handler.checkerRole());
    }

    private record Row(String kind, UUID makerId, String payload) {}

    private Row lock(UUID id) {
        List<Row> rows = jdbc.query("SELECT kind, maker_id, payload::text AS payload, status FROM approvals WHERE id = :id FOR UPDATE",
                Map.of("id", id), (rs, i) -> {
                    if (!"PENDING".equals(rs.getString("status"))) {
                        throw ApiException.conflict("already_decided");
                    }
                    return new Row(rs.getString("kind"), rs.getObject("maker_id", UUID.class), rs.getString("payload"));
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
