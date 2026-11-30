package rw.corebanking.aml;

import com.fasterxml.jackson.databind.JsonNode;
import java.text.Normalizer;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import rw.corebanking.approval.ApprovalService;
import rw.corebanking.audit.AuditService;
import rw.corebanking.calendar.BusinessDateService;
import rw.corebanking.common.ApiException;
import rw.corebanking.security.StaffPrincipal;

/**
 * The bank's own watch list: sanctioned people and entities, politically exposed persons and internal decisions,
 * entered by compliance one by one or pasted from a published list. Customers (their names, and the names of their
 * beneficial owners) are screened when they are opened or changed, whenever entries are added, and every night at
 * close of business. A match is recorded once per customer and entry and raises a WATCHLIST alert for compliance.
 * Names match when, after dropping accents, punctuation and case, every word of the shorter name (two words at
 * least) is in the longer one, in any order. Taking an entry off the list needs a second compliance officer.
 */
@Service
public class Watchlist {

    public static final String REMOVE_KIND = "WATCHLIST_REMOVE";
    static final Set<String> KINDS = Set.of("SANCTIONS", "PEP", "INTERNAL");

    private final NamedParameterJdbcTemplate jdbc;
    private final ApprovalService approvals;
    private final BusinessDateService days;
    private final AuditService audit;

    public Watchlist(NamedParameterJdbcTemplate jdbc, ApprovalService approvals, BusinessDateService days, AuditService audit) {
        this.jdbc = jdbc;
        this.approvals = approvals;
        this.days = days;
        this.audit = audit;
    }

    public record EntryIn(String name, String aliases, String kind, String source, String reference) {}

    public record ImportIn(String kind, String source, String text) {}

    public List<Map<String, Object>> entries(String q) {
        return jdbc.queryForList("""
                SELECT w.*, (SELECT count(*) FROM watchlist_hits h WHERE h.entry_id = w.id) AS hits FROM watchlist w
                WHERE CAST(:q AS text) IS NULL OR lower(w.name) LIKE :q OR lower(coalesce(w.aliases, '')) LIKE :q
                ORDER BY w.active DESC, w.name LIMIT 500
                """, new MapSqlParameterSource("q", q == null || q.isBlank() ? null : "%" + q.trim().toLowerCase(Locale.ROOT) + "%"));
    }

    public List<Map<String, Object>> hits() {
        return jdbc.queryForList("""
                SELECT h.first_seen, h.customer_id, c.number AS customer_number, c.display_name AS customer, c.status AS customer_status,
                       w.name AS entry, w.kind, w.source, w.reference, a.number AS alert, a.status AS alert_status
                FROM watchlist_hits h JOIN customers c ON c.id = h.customer_id JOIN watchlist w ON w.id = h.entry_id
                LEFT JOIN aml_alerts a ON a.id = h.alert_id
                ORDER BY h.first_seen DESC, c.display_name LIMIT 500
                """, Map.of());
    }

    /** Adds one entry and screens every customer against it; returns the entry and the matches found. */
    @Transactional
    public Map<String, Object> add(EntryIn in, StaffPrincipal by) {
        UUID id = insert(in, by, "");
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("id", id);
        out.put("matches", screenAll());
        return out;
    }

    /**
     * Pasted list: one entry per line, the name first, then other names after ';' (a line starting with # is
     * skipped). Returns how many entries were added and the matches found.
     */
    @Transactional
    public Map<String, Object> importList(ImportIn in, StaffPrincipal by) {
        if (in.text() == null || in.text().isBlank()) {
            throw ApiException.invalid("required", "text");
        }
        if (in.text().split("\\r?\\n").length > 5000) {
            throw ApiException.invalid("too_many_lines", "text");
        }
        int added = 0;
        int line = 0;
        for (String raw : in.text().split("\\r?\\n")) {
            line++;
            String l = raw.trim();
            if (l.isEmpty() || l.startsWith("#")) {
                continue;
            }
            String[] parts = l.split(";", 2);
            insert(new EntryIn(parts[0].trim(), parts.length > 1 ? parts[1].trim() : null, in.kind(), in.source(), null), by, "line " + line);
            added++;
        }
        if (added == 0) {
            throw ApiException.invalid("required", "text");
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("added", added);
        out.put("matches", screenAll());
        return out;
    }

    private UUID insert(EntryIn in, StaffPrincipal by, String where) {
        String field = where.isEmpty() ? "name" : "text";
        String name = in.name() == null ? "" : in.name().trim();
        if (name.isEmpty() || name.length() > 200 || words(name).isEmpty()) {
            throw ApiException.invalid(where.isEmpty() ? "required" : "invalid_line_" + where.replace("line ", ""), field);
        }
        String kind = in.kind() == null ? "" : in.kind().trim().toUpperCase(Locale.ROOT);
        if (!KINDS.contains(kind)) {
            throw ApiException.invalid("unknown_kind", "kind");
        }
        String source = in.source() == null ? "" : in.source().trim();
        if (source.isEmpty() || source.length() > 100) {
            throw ApiException.invalid("required", "source");
        }
        String aliases = in.aliases() == null || in.aliases().isBlank() ? null : in.aliases().trim();
        if (aliases != null && aliases.length() > 1000) {
            throw ApiException.invalid("too_long", "aliases");
        }
        String ref = in.reference() == null || in.reference().isBlank() ? null : in.reference().trim();
        UUID id = UUID.randomUUID();
        jdbc.update("""
                INSERT INTO watchlist (id, name, aliases, kind, source, reference, created_by) VALUES (:id, :n, :a, :k, :s, :r, :by)
                """, new MapSqlParameterSource().addValue("id", id).addValue("n", name).addValue("a", aliases).addValue("k", kind)
                .addValue("s", source).addValue("r", ref).addValue("by", by.id()));
        audit.record("watchlist.added", "watchlist", id, Map.of("name", name, "kind", kind, "source", source));
        return id;
    }

    @Transactional
    public UUID requestRemove(UUID id, String reason, StaffPrincipal maker) {
        Map<String, Object> w = jdbc.queryForList("SELECT * FROM watchlist WHERE id = :id", Map.of("id", id)).stream().findFirst()
                .orElseThrow(ApiException::notFound);
        if (!Boolean.TRUE.equals(w.get("active"))) {
            throw ApiException.conflict("entry_removed");
        }
        if (reason == null || reason.isBlank()) {
            throw ApiException.invalid("required", "reason");
        }
        String s = "Take " + w.get("name") + " (" + w.get("source") + ") off the watch list: " + reason.trim();
        return approvals.create(REMOVE_KIND, s.length() > 300 ? s.substring(0, 300) : s,
                Map.of("entry_id", id.toString(), "name", w.get("name"), "reason", reason.trim()), maker);
    }

    @Transactional
    public String approveRemove(JsonNode p) {
        UUID id = UUID.fromString(p.get("entry_id").asText());
        if (jdbc.update("UPDATE watchlist SET active = false WHERE id = :id AND active", Map.of("id", id)) == 0) {
            throw ApiException.conflict("entry_removed");
        }
        audit.record("watchlist.removed", "watchlist", id, Map.of("reason", p.get("reason").asText()));
        return p.get("name").asText();
    }

    // ---- screening -----------------------------------------------------------------------------------------------

    private record Entry(UUID id, String name, String kind, String source, List<Set<String>> names) {}

    private List<Entry> active() {
        return jdbc.query("SELECT id, name, aliases, kind, source FROM watchlist WHERE active", Map.of(), (rs, i) -> {
            List<Set<String>> names = new ArrayList<>();
            names.add(words(rs.getString("name")));
            String aliases = rs.getString("aliases");
            if (aliases != null) {
                for (String a : aliases.split(";")) {
                    if (!words(a).isEmpty()) {
                        names.add(words(a));
                    }
                }
            }
            return new Entry(rs.getObject("id", UUID.class), rs.getString("name"), rs.getString("kind"), rs.getString("source"), names);
        });
    }

    static Set<String> words(String s) {
        if (s == null) {
            return Set.of();
        }
        String plain = Normalizer.normalize(s, Normalizer.Form.NFD).replaceAll("\\p{M}", "").toLowerCase(Locale.ROOT)
                .replaceAll("[^\\p{L}\\p{N}]+", " ").trim();
        return plain.isEmpty() ? Set.of() : new TreeSet<>(Arrays.asList(plain.split(" ")));
    }

    static boolean matches(Set<String> a, Set<String> b) {
        if (a.isEmpty() || b.isEmpty()) {
            return false;
        }
        Set<String> shorter = a.size() <= b.size() ? a : b;
        Set<String> longer = shorter == a ? b : a;
        if (shorter.size() < 2 && longer.size() >= 2) {
            return false;   // one word alone (a first name, say) is not enough against a full name
        }
        return longer.containsAll(shorter);
    }

    /** The names a customer is known by: their own, legal, trading and their current beneficial owners'. */
    private Set<String> namesOf(UUID customer) {
        Set<String> out = new LinkedHashSet<>();
        for (Map<String, Object> c : jdbc.queryForList("""
                SELECT display_name, legal_name, trading_name, concat_ws(' ', first_name, other_names, last_name) AS full_name
                FROM customers WHERE id = :id
                """, Map.of("id", customer))) {
            for (Object v : c.values()) {
                if (v != null && !v.toString().isBlank()) {
                    out.add(v.toString());
                }
            }
        }
        out.addAll(jdbc.queryForList("SELECT full_name FROM beneficial_owners WHERE customer_id = :id AND removed_at IS NULL",
                Map.of("id", customer), String.class));
        return out;
    }

    /** Matches of one customer against the active list (what the person approving a new customer sees). */
    public List<Map<String, Object>> matchesFor(UUID customer) {
        return matchesFor(customer, active());
    }

    private List<Map<String, Object>> matchesFor(UUID customer, List<Entry> entries) {
        List<Map<String, Object>> out = new ArrayList<>();
        Set<String> names = namesOf(customer);
        for (Entry e : entries) {
            for (String n : names) {
                Set<String> w = words(n);
                if (e.names().stream().anyMatch(x -> matches(w, x))) {
                    Map<String, Object> m = new LinkedHashMap<>();
                    m.put("entry_id", e.id().toString());
                    m.put("entry", e.name());
                    m.put("kind", e.kind());
                    m.put("source", e.source());
                    m.put("name", n);
                    out.add(m);
                    break;
                }
            }
        }
        return out;
    }

    /** Screens one customer now; new matches are recorded and alerted. Returns every current match. */
    @Transactional
    public List<Map<String, Object>> screen(UUID customer) {
        List<Map<String, Object>> found = matchesFor(customer, active());
        record(customer, found, days.current().date());
        return found;
    }

    /** Screens every customer not closed or rejected; returns how many new matches were found. */
    @Transactional
    public int screenAll() {
        return screenAll(days.current().date());
    }

    public int screenAll(LocalDate day) {
        List<Entry> entries = active();
        if (entries.isEmpty()) {
            return 0;
        }
        int n = 0;
        for (UUID c : jdbc.queryForList("SELECT id FROM customers WHERE status NOT IN ('CLOSED', 'REJECTED')", Map.of(), UUID.class)) {
            n += record(c, matchesFor(c, entries), day);
        }
        return n;
    }

    private int record(UUID customer, List<Map<String, Object>> found, LocalDate day) {
        int n = 0;
        boolean alerting = Boolean.TRUE.equals(jdbc.queryForList("SELECT enabled FROM aml_rules WHERE code = 'WATCHLIST'", Map.of(), Boolean.class)
                .stream().findFirst().orElse(false));
        for (Map<String, Object> m : found) {
            UUID entry = UUID.fromString((String) m.get("entry_id"));
            int fresh = jdbc.update("""
                    INSERT INTO watchlist_hits (customer_id, entry_id, first_seen) VALUES (:c, :e, :d) ON CONFLICT DO NOTHING
                    """, new MapSqlParameterSource().addValue("c", customer).addValue("e", entry).addValue("d", day));
            if (fresh == 0) {
                continue;
            }
            n++;
            if (alerting) {
                UUID alert = UUID.randomUUID();
                String details = "Watch list match: " + m.get("name") + " ~ " + m.get("entry") + " (" + String.valueOf(m.get("kind"))
                        .toLowerCase(Locale.ROOT) + ", " + m.get("source") + ")";
                jdbc.update("""
                        INSERT INTO aml_alerts (id, number, rule, customer_id, business_date, amount, details)
                        VALUES (:id, 'AML' || nextval('aml_alert_seq'), 'WATCHLIST', :c, :d, 0, :details)
                        """, new MapSqlParameterSource().addValue("id", alert).addValue("c", customer).addValue("d", day)
                        .addValue("details", details.length() > 400 ? details.substring(0, 400) : details));
                jdbc.update("UPDATE watchlist_hits SET alert_id = :a WHERE customer_id = :c AND entry_id = :e",
                        Map.of("a", alert, "c", customer, "e", entry));
            }
            audit.record("watchlist.match", "customer", customer, Map.of("entry", m.get("entry")));
        }
        return n;
    }
}
