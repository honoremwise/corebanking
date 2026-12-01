package rw.corebanking.approval;

import com.fasterxml.jackson.databind.JsonNode;
import java.math.BigDecimal;
import java.sql.Array;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import rw.corebanking.audit.AuditService;
import rw.corebanking.common.ApiException;
import rw.corebanking.fx.Rates;
import rw.corebanking.security.StaffPrincipal;

/**
 * Approval routes. For one kind of request a route says who may submit it (by role), which roles approve it level
 * after level, and when it applies: an amount range (in RWF) and the branch of the person asking. Routes are tried
 * by priority; the first that matches decides. When routes match but none lets the person submit, the request is
 * refused. When none matches, the request is approved as before: one level, by whoever has its approve permission.
 * Routes are set by an administrator and approved by a second one; they never apply to role or route changes.
 */
@Service
public class ApprovalRoutes {

    public static final String KIND = "APPROVAL_ROUTE";
    /** Requests that change who may do what are never routed, so they can always be approved by administrators. */
    static final Set<String> FIXED = Set.of("ROLE_CHANGE", KIND);
    /** Where an amount is found in a request, in this order, and the currency it is in. */
    static final List<String> AMOUNT_KEYS = List.of("amount", "principal", "value", "outstanding", "overdraft_limit", "limit");

    private final NamedParameterJdbcTemplate jdbc;
    private final AuditService audit;
    private final ObjectProvider<Rates> rates;
    private final Set<String> kinds;

    public ApprovalRoutes(NamedParameterJdbcTemplate jdbc, AuditService audit, ObjectProvider<Rates> rates, List<ApprovalHandler> handlers) {
        this.jdbc = jdbc;
        this.audit = audit;
        this.rates = rates;
        this.kinds = handlers.stream().map(ApprovalHandler::kind).filter(k -> !FIXED.contains(k)).collect(Collectors.toCollection(java.util.TreeSet::new));
    }

    public record RouteIn(UUID id, String kind, String name, Integer priority, BigDecimal minAmount, BigDecimal maxAmount, UUID branchId,
                          List<String> submitRoles, List<String> steps, Boolean active) {}

    /** A route chosen for a request: what is stored on it. */
    public record Chosen(UUID routeId, List<String> steps, BigDecimal amount) {}

    public Set<String> kinds() {
        return kinds;
    }

    public List<Map<String, Object>> list() {
        List<Map<String, Object>> rows = jdbc.queryForList("""
                SELECT r.id, r.kind, r.name, r.priority, r.min_amount, r.max_amount, r.branch_id, b.code AS branch_code, b.name AS branch_name,
                       array_to_string(r.submit_roles, ',') AS submit_roles, array_to_string(r.steps, ',') AS steps, r.active, r.created_at,
                       s.full_name AS created_by
                FROM approval_routes r LEFT JOIN branches b ON b.id = r.branch_id JOIN staff s ON s.id = r.created_by
                ORDER BY r.active DESC, r.kind, r.priority, r.name
                """, Map.of());
        for (Map<String, Object> r : rows) {
            r.put("submit_roles", split((String) r.get("submit_roles")));
            r.put("steps", split((String) r.get("steps")));
        }
        return rows;
    }

    private static List<String> split(String s) {
        return s == null || s.isEmpty() ? List.of() : Arrays.asList(s.split(","));
    }

    // ---- setting routes ---------------------------------------------------------------------------------------------

    /** Checks a new or changed route and returns what goes into the approval request. */
    public Map<String, Object> check(RouteIn in) {
        Map<String, Object> p = new LinkedHashMap<>();
        if (in.id() != null) {
            Integer known = jdbc.queryForObject("SELECT count(*) FROM approval_routes WHERE id = :id", Map.of("id", in.id()), Integer.class);
            if (known == null || known == 0) {
                throw ApiException.notFound();
            }
            p.put("id", in.id().toString());
        }
        String kind = in.kind() == null ? "" : in.kind().trim().toUpperCase(Locale.ROOT);
        if (!kinds.contains(kind)) {
            throw ApiException.invalid("unknown_kind", "kind");
        }
        String name = in.name() == null ? "" : in.name().trim();
        if (name.isEmpty() || name.length() > 120) {
            throw ApiException.invalid("required", "name");
        }
        int priority = in.priority() == null ? 100 : in.priority();
        if (priority < 1 || priority > 999) {
            throw ApiException.invalid("invalid", "priority");
        }
        if (in.minAmount() != null && in.minAmount().signum() < 0 || in.maxAmount() != null && in.maxAmount().signum() <= 0) {
            throw ApiException.invalid("invalid_amount", "min_amount");
        }
        if (in.minAmount() != null && in.maxAmount() != null && in.minAmount().compareTo(in.maxAmount()) > 0) {
            throw ApiException.invalid("min_above_max", "max_amount");
        }
        if (in.branchId() != null) {
            Integer b = jdbc.queryForObject("SELECT count(*) FROM branches WHERE id = :id AND active", Map.of("id", in.branchId()), Integer.class);
            if (b == null || b == 0) {
                throw ApiException.invalid("unknown_branch", "branch_id");
            }
        }
        List<String> steps = roles(in.steps(), "steps");
        if (steps.isEmpty() || steps.size() > 5) {
            throw ApiException.invalid("steps_one_to_five", "steps");
        }
        if (new LinkedHashSet<>(steps).size() != steps.size()) {
            throw ApiException.invalid("steps_repeat_role", "steps");
        }
        List<String> submit = roles(in.submitRoles(), "submit_roles");
        p.put("kind", kind);
        p.put("name", name);
        p.put("priority", priority);
        p.put("min_amount", in.minAmount() == null ? null : in.minAmount().toPlainString());
        p.put("max_amount", in.maxAmount() == null ? null : in.maxAmount().toPlainString());
        p.put("branch_id", in.branchId() == null ? null : in.branchId().toString());
        p.put("submit_roles", submit);
        p.put("steps", steps);
        p.put("active", in.active() == null || in.active());
        return p;
    }

    private List<String> roles(List<String> in, String field) {
        List<String> out = new ArrayList<>();
        if (in == null) {
            return out;
        }
        Set<String> known = Set.copyOf(jdbc.queryForList("SELECT code FROM roles", Map.of(), String.class));
        for (String r : in) {
            String code = r == null ? "" : r.trim().toUpperCase(Locale.ROOT);
            if (code.isEmpty()) {
                continue;
            }
            if (!known.contains(code)) {
                throw ApiException.invalid("unknown_role", field);
            }
            out.add(code);
        }
        return out;
    }

    public String summary(Map<String, Object> p) {
        StringBuilder s = new StringBuilder(p.containsKey("id") ? "Change approval route " : "New approval route ").append(p.get("name"))
                .append(" for ").append(p.get("kind")).append(": ").append(String.join(" → ", strings(p.get("steps"))));
        if (Boolean.FALSE.equals(p.get("active"))) {
            s.append(" (switched off)");
        }
        return s.length() > 300 ? s.substring(0, 300) : s.toString();
    }

    @SuppressWarnings("unchecked")
    private static List<String> strings(Object o) {
        return o instanceof List<?> l ? (List<String>) l : List.of();
    }

    @Transactional
    public String apply(JsonNode p, UUID maker) {
        UUID id = p.hasNonNull("id") ? UUID.fromString(p.get("id").asText()) : UUID.randomUUID();
        MapSqlParameterSource q = new MapSqlParameterSource().addValue("id", id).addValue("kind", p.get("kind").asText())
                .addValue("name", p.get("name").asText()).addValue("priority", p.get("priority").asInt())
                .addValue("min", p.hasNonNull("min_amount") ? new BigDecimal(p.get("min_amount").asText()) : null)
                .addValue("max", p.hasNonNull("max_amount") ? new BigDecimal(p.get("max_amount").asText()) : null)
                .addValue("branch", p.hasNonNull("branch_id") ? UUID.fromString(p.get("branch_id").asText()) : null)
                .addValue("submit", text(p.get("submit_roles"))).addValue("steps", text(p.get("steps")))
                .addValue("active", p.get("active").asBoolean()).addValue("by", maker);
        if (p.hasNonNull("id")) {
            jdbc.update("""
                    UPDATE approval_routes SET kind = :kind, name = :name, priority = :priority, min_amount = :min, max_amount = :max,
                        branch_id = :branch, submit_roles = coalesce(string_to_array(CAST(:submit AS text), ','), '{}'), steps = string_to_array(CAST(:steps AS text), ','),
                        active = :active
                    WHERE id = :id
                    """, q);
        } else {
            jdbc.update("""
                    INSERT INTO approval_routes (id, kind, name, priority, min_amount, max_amount, branch_id, submit_roles, steps, active, created_by)
                    VALUES (:id, :kind, :name, :priority, :min, :max, :branch, coalesce(string_to_array(CAST(:submit AS text), ','), '{}'),
                            string_to_array(CAST(:steps AS text), ','), :active, :by)
                    """, q);
        }
        audit.record("approval_route.saved", "approval_route", id, Map.of("kind", p.get("kind").asText(), "name", p.get("name").asText()));
        return p.get("name").asText();
    }

    private static String text(JsonNode list) {
        List<String> out = new ArrayList<>();
        if (list != null) {
            list.forEach(n -> out.add(n.asText()));
        }
        return out.isEmpty() ? null : String.join(",", out);
    }

    // ---- choosing a route ---------------------------------------------------------------------------------------------

    /** The amount a request is about, in RWF (null when it has none). */
    BigDecimal amount(JsonNode payload) {
        if (payload == null || !payload.isObject()) {
            return null;
        }
        for (String k : AMOUNT_KEYS) {
            JsonNode v = payload.get(k);
            if (v != null && !v.isNull() && (v.isNumber() || v.isTextual() && v.asText().matches("-?\\d+(\\.\\d+)?"))) {
                BigDecimal a = new BigDecimal(v.asText()).abs();
                String currency = payload.hasNonNull("currency") ? payload.get("currency").asText().trim() : null;
                if (currency != null && !currency.isEmpty()) {
                    Rates r = rates.getIfAvailable();
                    if (r != null && r.foreign(currency)) {
                        try {
                            return r.toBase(currency, a, r.today());
                        } catch (RuntimeException e) {
                            return a;   // no rate yet: compared as it stands
                        }
                    }
                }
                return a;
            }
        }
        return null;
    }

    /** The size of a posted journal entry in RWF: its largest currency's debits, converted at the mid rate. */
    public BigDecimal entryAmount(String ref) {
        BigDecimal max = BigDecimal.ZERO;
        for (Map<String, Object> r : jdbc.queryForList("""
                SELECT trim(l.currency) AS currency, sum(l.debit) AS debit FROM journal_lines l JOIN journal_entries e ON e.id = l.entry_id
                WHERE e.ref = :ref GROUP BY l.currency
                """, Map.of("ref", ref))) {
            BigDecimal d = (BigDecimal) r.get("debit");
            String c = (String) r.get("currency");
            Rates rt = rates.getIfAvailable();
            if (rt != null && rt.foreign(c)) {
                try {
                    d = rt.toBase(c, d, rt.today());
                } catch (RuntimeException e) {
                    // no rate: as it stands
                }
            }
            max = max.max(d);
        }
        return max;
    }

    /** The route for a request being made now, or null for the usual single approval. Refuses a submitter the route does not allow. */
    Chosen choose(String kind, JsonNode payload, StaffPrincipal maker) {
        if (FIXED.contains(kind)) {
            return null;
        }
        BigDecimal amount = amount(payload);
        List<Map<String, Object>> routes = jdbc.query("""
                SELECT id, array_to_string(submit_roles, ',') AS submit, steps FROM approval_routes
                WHERE active AND kind = :kind
                  AND (min_amount IS NULL OR (CAST(:amount AS numeric) IS NOT NULL AND :amount >= min_amount))
                  AND (max_amount IS NULL OR (CAST(:amount AS numeric) IS NOT NULL AND :amount <= max_amount))
                  AND (branch_id IS NULL OR branch_id = :branch)
                ORDER BY priority, (branch_id IS NULL), (min_amount IS NULL AND max_amount IS NULL), name
                """, new MapSqlParameterSource().addValue("kind", kind).addValue("amount", amount).addValue("branch", maker.branchId()), (rs, i) -> {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", rs.getObject("id", UUID.class));
            m.put("submit", split(rs.getString("submit")));
            m.put("steps", array(rs.getArray("steps")));
            return m;
        });
        if (routes.isEmpty()) {
            return null;
        }
        for (Map<String, Object> r : routes) {
            List<String> submit = strings(r.get("submit"));
            if (submit.isEmpty() || submit.stream().anyMatch(maker.roles()::contains)) {
                return new Chosen((UUID) r.get("id"), strings(r.get("steps")), amount);
            }
        }
        throw new ApiException(HttpStatus.FORBIDDEN, "not_allowed_to_submit");
    }

    static List<String> array(Array a) throws SQLException {
        return a == null ? null : Arrays.asList((String[]) a.getArray());
    }
}
