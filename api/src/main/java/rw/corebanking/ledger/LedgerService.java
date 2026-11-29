package rw.corebanking.ledger;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Collectors;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import rw.corebanking.audit.AuditService;
import rw.corebanking.calendar.BusinessDateService;
import rw.corebanking.common.ApiException;
import rw.corebanking.common.Money;
import rw.corebanking.calendar.CalendarSettings;
import rw.corebanking.gl.GlAccount;
import rw.corebanking.gl.GlAccounts;

/**
 * The posting engine. Every movement of money is one journal entry of two lines or more that balances in each
 * currency, booked on the open business date. Entries are never changed: a mistake is reversed by a new entry.
 * The database checks the same rules again (append-only tables, balance checked at commit).
 */
@Service
public class LedgerService {

    private static final DateTimeFormatter REF_DATE = DateTimeFormatter.BASIC_ISO_DATE;
    private final NamedParameterJdbcTemplate jdbc;
    private final GlAccounts accounts;
    private final BusinessDateService days;
    private final AuditService audit;
    private final CalendarSettings calendar;

    public LedgerService(NamedParameterJdbcTemplate jdbc, GlAccounts accounts, BusinessDateService days, AuditService audit,
                         CalendarSettings calendar) {
        this.jdbc = jdbc;
        this.accounts = accounts;
        this.days = days;
        this.audit = audit;
        this.calendar = calendar;
    }

    public record Line(UUID glAccountId, BigDecimal debit, BigDecimal credit, String narrative) {}

    /** What to book. {@code source} says where it came from (MANUAL, REVERSAL, OPENING, and later TELLER, ...). */
    public record Posting(String narrative, String source, LocalDate valueDate, UUID branchId, UUID makerId,
                          UUID checkerId, Long reversalOf, List<Line> lines) {}

    public record EntryLine(String glCode, String glName, String currency, BigDecimal debit, BigDecimal credit, String narrative) {}

    public record Entry(long id, String ref, LocalDate businessDate, LocalDate valueDate, OffsetDateTime postedAt,
                        String narrative, String source, UUID branchId, String maker, String checker, String reversalOf,
                        String reversedBy, List<EntryLine> lines) {}

    /** Checks a posting without booking it (a maker's request is checked when made, and again when approved). */
    public void check(Posting p) {
        validate(p, false);
        valueDate(p, days.current().date());
    }

    @Transactional
    public Entry post(Posting p) {
        return postOn(p, days.openForPosting());
    }

    /** For close-of-business jobs: booked on the day being closed (its status is CLOSING). */
    @Transactional
    public Entry postDuringClose(Posting p, LocalDate closing) {
        Integer closingNow = jdbc.queryForObject("SELECT count(*) FROM business_dates WHERE business_date = :d AND status = 'CLOSING'",
                Map.of("d", closing), Integer.class);
        if (closingNow == null || closingNow == 0) {
            throw new IllegalStateException("Close of business is not running for " + closing);
        }
        return postOn(p, closing);
    }

    private Entry postOn(Posting p, LocalDate businessDate) {
        Map<UUID, GlAccount> used = validate(p, true);
        LocalDate valueDate = valueDate(p, businessDate);
        Long seq = jdbc.queryForObject("SELECT nextval('journal_ref_seq')", Map.of(), Long.class);
        String ref = "JE" + businessDate.format(REF_DATE) + "-" + String.format("%06d", seq);
        Long id = jdbc.queryForObject("""
                INSERT INTO journal_entries (ref, business_date, value_date, narrative, source, branch_id, maker_id, checker_id, reversal_of)
                VALUES (:ref, :bd, :vd, :narrative, :source, :branch, :maker, :checker, :reversalOf) RETURNING id
                """, new MapSqlParameterSource().addValue("ref", ref).addValue("bd", businessDate).addValue("vd", valueDate)
                .addValue("narrative", p.narrative().trim()).addValue("source", p.source()).addValue("branch", p.branchId())
                .addValue("maker", p.makerId()).addValue("checker", p.checkerId()).addValue("reversalOf", p.reversalOf()), Long.class);
        for (Line line : p.lines()) {
            jdbc.update("""
                    INSERT INTO journal_lines (entry_id, gl_account_id, currency, debit, credit, narrative)
                    VALUES (:entry, :gl, :currency, :debit, :credit, :narrative)
                    """, new MapSqlParameterSource().addValue("entry", id).addValue("gl", line.glAccountId())
                    .addValue("currency", used.get(line.glAccountId()).currency())
                    .addValue("debit", Money.zeroIfNull(line.debit())).addValue("credit", Money.zeroIfNull(line.credit()))
                    .addValue("narrative", line.narrative()));
        }
        Map<String, Object> details = new HashMap<>();
        details.put("ref", ref);
        details.put("source", p.source());
        details.put("lines", p.lines().size());
        audit.record("journal.posted", "journal", ref, details);
        return byId(id).orElseThrow();
    }

    /** Books the mirror image of an entry. An entry is reversed at most once; a reversal is not reversed. */
    @Transactional
    public Entry reverse(String ref, String reason, UUID makerId, UUID checkerId) {
        Entry original = checkReversible(ref);
        List<Line> lines = new ArrayList<>();
        Map<String, UUID> ids = idsByCode(original);
        for (EntryLine l : original.lines()) {
            lines.add(new Line(ids.get(l.glCode()), l.credit().signum() > 0 ? l.credit() : null,
                    l.debit().signum() > 0 ? l.debit() : null, l.narrative()));
        }
        String narrative = ("Reversal of " + original.ref() + ": " + reason.trim());
        return post(new Posting(narrative.length() > 300 ? narrative.substring(0, 300) : narrative, "REVERSAL", null,
                original.branchId(), makerId, checkerId, original.id(), lines));
    }

    public Entry checkReversible(String ref) {
        Entry original = byRef(ref).orElseThrow(ApiException::notFound);
        if (original.reversalOf() != null) {
            throw ApiException.conflict("is_a_reversal");
        }
        if (original.reversedBy() != null) {
            throw ApiException.conflict("already_reversed");
        }
        Integer onAccounts = jdbc.queryForObject("SELECT count(*) FROM account_entries WHERE journal_id = :id",
                Map.of("id", original.id()), Integer.class);
        if (onAccounts != null && onAccounts > 0) {
            throw ApiException.conflict("use_account_reversal");  // customers' balances must move with it
        }
        return original;
    }

    public Optional<Entry> byRef(String ref) {
        List<Long> ids = jdbc.query("SELECT id FROM journal_entries WHERE ref = :ref", Map.of("ref", ref), (rs, i) -> rs.getLong(1));
        return ids.isEmpty() ? Optional.empty() : byId(ids.get(0));
    }

    public Optional<Entry> byId(long id) {
        List<Entry> found = jdbc.query("""
                SELECT e.*, m.full_name AS maker, c.full_name AS checker, o.ref AS reversal_of_ref,
                       (SELECT r.ref FROM journal_entries r WHERE r.reversal_of = e.id) AS reversed_by
                FROM journal_entries e JOIN staff m ON m.id = e.maker_id LEFT JOIN staff c ON c.id = e.checker_id
                LEFT JOIN journal_entries o ON o.id = e.reversal_of WHERE e.id = :id
                """, Map.of("id", id), (rs, i) -> new Entry(rs.getLong("id"), rs.getString("ref"),
                rs.getObject("business_date", LocalDate.class), rs.getObject("value_date", LocalDate.class),
                rs.getObject("posted_at", OffsetDateTime.class), rs.getString("narrative"), rs.getString("source"),
                rs.getObject("branch_id", UUID.class), rs.getString("maker"), rs.getString("checker"),
                rs.getString("reversal_of_ref"), rs.getString("reversed_by"), List.of()));
        if (found.isEmpty()) {
            return Optional.empty();
        }
        Entry e = found.get(0);
        List<EntryLine> lines = jdbc.query("""
                SELECT a.code, a.name, l.currency, l.debit, l.credit, l.narrative FROM journal_lines l
                JOIN gl_accounts a ON a.id = l.gl_account_id WHERE l.entry_id = :id ORDER BY l.id
                """, Map.of("id", id), (rs, i) -> new EntryLine(rs.getString("code"), rs.getString("name"), rs.getString("currency"),
                rs.getBigDecimal("debit"), rs.getBigDecimal("credit"), rs.getString("narrative")));
        return Optional.of(new Entry(e.id(), e.ref(), e.businessDate(), e.valueDate(), e.postedAt(), e.narrative(), e.source(),
                e.branchId(), e.maker(), e.checker(), e.reversalOf(), e.reversedBy(), lines));
    }

    /**
     * The value date (the business date when none is given): never after the business date, and back-valued at most
     * the calendar's "back value days" before it (a bank setting, changed with an authoriser). A reversal keeps to the same rule: it is booked today.
     */
    private LocalDate valueDate(Posting p, LocalDate businessDate) {
        LocalDate valueDate = p.valueDate() == null ? businessDate : p.valueDate();
        if (valueDate.isAfter(businessDate)) {
            throw ApiException.invalid("value_date_in_future", "value_date");
        }
        if (valueDate.isBefore(businessDate.minusDays(calendar.settings().backValueDays()))) {
            throw ApiException.invalid("value_date_too_old", "value_date");
        }
        return valueDate;
    }

    private Map<String, UUID> idsByCode(Entry e) {
        Map<String, UUID> out = new HashMap<>();
        for (EntryLine l : e.lines()) {
            out.computeIfAbsent(l.glCode(), code -> accounts.byCode(code).orElseThrow().id());
        }
        return out;
    }

    private Map<UUID, GlAccount> validate(Posting p, boolean posting) {
        if (p.narrative() == null || p.narrative().isBlank() || p.narrative().length() > 300) {
            throw ApiException.invalid("narrative_required", "narrative");
        }
        if (p.lines() == null || p.lines().size() < 2) {
            throw ApiException.invalid("two_lines_or_more", "lines");
        }
        if (p.lines().size() > 500) {
            throw ApiException.invalid("too_many_lines", "lines");
        }
        Set<UUID> ids = new LinkedHashSet<>();
        p.lines().forEach(l -> ids.add(l.glAccountId()));
        Map<UUID, GlAccount> found = accounts.byIds(ids).stream().collect(Collectors.toMap(GlAccount::id, Function.identity()));
        Map<String, BigDecimal> balance = new HashMap<>();
        for (int i = 0; i < p.lines().size(); i++) {
            Line line = p.lines().get(i);
            String field = "lines." + i;
            GlAccount account = found.get(line.glAccountId());
            if (account == null) {
                throw ApiException.invalid("unknown_account", field + ".gl_code");
            }
            if (!account.postable() || !account.active()) {
                throw ApiException.invalid("account_not_postable", field + ".gl_code");
            }
            if (("MANUAL".equals(p.source())) && !account.manualPosting()) {
                throw ApiException.invalid("system_account", field + ".gl_code");  // e.g. customer deposits: only through their accounts
            }
            boolean debit = line.debit() != null && line.debit().signum() != 0;
            boolean credit = line.credit() != null && line.credit().signum() != 0;
            if (debit == credit) {
                throw ApiException.invalid("debit_or_credit", field);
            }
            BigDecimal amount = Money.positive(debit ? line.debit() : line.credit(), field + (debit ? ".debit" : ".credit"));
            balance.merge(account.currency(), debit ? amount : amount.negate(), BigDecimal::add);
        }
        for (Map.Entry<String, BigDecimal> e : balance.entrySet()) {
            if (e.getValue().signum() != 0) {
                throw ApiException.invalid("not_balanced", "lines");
            }
        }
        return found;
    }
}
