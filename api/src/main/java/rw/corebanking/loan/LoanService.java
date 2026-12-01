package rw.corebanking.loan;

import com.fasterxml.jackson.databind.JsonNode;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import rw.corebanking.account.AccountLedger;
import rw.corebanking.account.AccountLedger.Booking;
import rw.corebanking.account.AccountLedger.GlLeg;
import rw.corebanking.account.AccountLedger.Leg;
import rw.corebanking.approval.ApprovalService;
import rw.corebanking.audit.AuditService;
import rw.corebanking.calendar.BusinessDateService;
import rw.corebanking.common.ApiException;
import rw.corebanking.common.Money;
import rw.corebanking.ledger.LedgerService;
import rw.corebanking.security.StaffPrincipal;

/**
 * Lending. A credit officer applies for a loan on a customer's account; a credit manager approves it, which disburses
 * the principal into the account, takes the arrangement fee (deferred, then earned over the term) and fixes the
 * repayment schedule. Repayments pay due interest, then due principal, oldest first; anything more prepays principal
 * from the last instalment back (cancelling those instalments' interest). Interest is earned on each due date. At close
 * of business, what is due is collected from the account as far as its available balance allows, days past due set the
 * loan's class, and the provision follows the class. A loan can be written off (credit manager asks, finance approves).
 *
 * <p>GLs: 1400 loans, 1410 interest receivable, 1490 provisions, 2450 deferred fees, 4010 interest income, 4100 fees,
 * 5300 provision expense.
 */
@Service
public class LoanService {

    public static final String PRODUCT_KIND = "LOAN_PRODUCT";
    public static final String APPROVAL_KIND = "LOAN_APPROVAL";
    public static final String WRITE_OFF_KIND = "LOAN_WRITE_OFF";
    public static final String CLASSES_KIND = "LOAN_CLASSES";
    public static final String RESTRUCTURE_KIND = "LOAN_RESTRUCTURE";

    static final String LOANS = "1400";
    static final String INTEREST_RECEIVABLE = "1410";
    static final String PROVISIONS = "1490";
    static final String DEFERRED_FEES = "2450";
    static final String INTEREST_INCOME = "4010";
    static final String FEES = "4100";
    static final String PROVISION_EXPENSE = "5300";
    static final String SUSPENSE = "2460";

    private static final BigDecimal HUNDRED = new BigDecimal("100");

    private final NamedParameterJdbcTemplate jdbc;
    private final AccountLedger ledger;
    private final ApprovalService approvals;
    private final BusinessDateService days;
    private final AuditService audit;
    private final rw.corebanking.credit.Exposure exposure;
    private final Collateral collateral;

    public LoanService(NamedParameterJdbcTemplate jdbc, AccountLedger ledger, ApprovalService approvals, BusinessDateService days,
                       AuditService audit, rw.corebanking.credit.Exposure exposure, Collateral collateral) {
        this.exposure = exposure;
        this.collateral = collateral;
        this.jdbc = jdbc;
        this.ledger = ledger;
        this.approvals = approvals;
        this.days = days;
        this.audit = audit;
    }

    // ---- products ------------------------------------------------------------------------------------------------

    public record ProductIn(String code, String name, String method, BigDecimal interestRate, BigDecimal minAmount,
                            BigDecimal maxAmount, Integer minTerm, Integer maxTerm, Integer graceMonths, BigDecimal feePercent,
                            Map<String, String> gls, List<ClassIn> classes, String status) {}

    /** A lending GL a product may set: its column, the bank's default, and the type it must be. */
    record GlRole(String key, String column, String defaultCode, String type, String label) {}

    static final List<GlRole> GL_ROLES = List.of(
            new GlRole("loans", "loans_gl_id", LOANS, "ASSET", "Loans"),
            new GlRole("interest_receivable", "interest_receivable_gl_id", INTEREST_RECEIVABLE, "ASSET", "Interest due"),
            new GlRole("interest_income", "interest_income_gl_id", INTEREST_INCOME, "INCOME", "Interest income"),
            new GlRole("fee_income", "fee_income_gl_id", FEES, "INCOME", "Fee income"),
            new GlRole("deferred_fee", "deferred_fee_gl_id", DEFERRED_FEES, "LIABILITY", "Fees not yet earned"),
            new GlRole("provision", "provision_gl_id", PROVISIONS, "ASSET", "Provisions"),
            new GlRole("provision_expense", "provision_expense_gl_id", PROVISION_EXPENSE, "EXPENSE", "Provision expense"),
            new GlRole("suspense", "suspense_gl_id", SUSPENSE, "LIABILITY", "Interest in suspense"));

    public List<Map<String, Object>> products() {
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map<String, Object> r : jdbc.queryForList("SELECT * FROM loan_products ORDER BY code", Map.of())) {
            Map<String, Object> x = new LinkedHashMap<>(r);
            Map<String, Object> gls = new LinkedHashMap<>();
            for (GlRole g : GL_ROLES) {
                Object id = x.remove(g.column());
                gls.put(g.key(), id == null ? null : jdbc.queryForObject("SELECT code FROM gl_accounts WHERE id = :id", Map.of("id", id), String.class));
            }
            x.put("gls", gls);
            x.put("classes", jdbc.queryForList("""
                    SELECT c.code, k.name, c.min_days_past_due, c.provision_percent FROM loan_product_classes c JOIN loan_classes k ON k.code = c.code
                    WHERE c.product_id = :p ORDER BY c.min_days_past_due
                    """, Map.of("p", r.get("id"))));
            x.put("loans", jdbc.queryForObject("SELECT count(*) FROM loans WHERE product_id = :p", Map.of("p", r.get("id")), Integer.class));
            out.add(x);
        }
        return out;
    }

    public List<Map<String, Object>> glRoles() {
        return GL_ROLES.stream().map(g -> Map.<String, Object>of("key", g.key(), "label", g.label(), "default", g.defaultCode(), "type", g.type())).toList();
    }

    /** New product (code not yet used) or a change to one (the code of an existing product). */
    @Transactional
    public UUID requestProduct(ProductIn in, StaffPrincipal maker) {
        return requestProduct(in, false, maker);
    }

    @Transactional
    public UUID requestProduct(ProductIn in, boolean changing, StaffPrincipal maker) {
        String code = in.code() == null ? "" : in.code().trim().toUpperCase(Locale.ROOT);
        if (!code.matches("[A-Z0-9-]{2,20}")) {
            throw ApiException.invalid("invalid", "code");
        }
        List<Map<String, Object>> existing = jdbc.queryForList("SELECT * FROM loan_products WHERE code = :c", Map.of("c", code));
        if (!changing && !existing.isEmpty()) {
            throw ApiException.invalid("duplicate", "code");
        }
        if (changing && existing.isEmpty()) {
            throw ApiException.notFound();
        }
        if (in.name() == null || in.name().isBlank() || in.name().length() > 120) {
            throw ApiException.invalid("required", "name");
        }
        String method = in.method() == null ? "" : in.method().trim().toUpperCase(Locale.ROOT);
        if (!List.of("ANNUITY", "DECLINING", "FLAT").contains(method)) {
            throw ApiException.invalid("invalid", "method");
        }
        BigDecimal rate = in.interestRate();
        if (rate == null || rate.signum() < 0 || rate.compareTo(HUNDRED) > 0) {
            throw ApiException.invalid("invalid", "interest_rate");
        }
        BigDecimal min = Money.positive(in.minAmount(), "min_amount");
        BigDecimal max = Money.positive(in.maxAmount(), "max_amount");
        if (max.compareTo(min) < 0) {
            throw ApiException.invalid("below_minimum", "max_amount");
        }
        int minTerm = in.minTerm() == null ? 0 : in.minTerm();
        int maxTerm = in.maxTerm() == null ? 0 : in.maxTerm();
        if (minTerm < 1) {
            throw ApiException.invalid("invalid", "min_term");
        }
        if (maxTerm < minTerm || maxTerm > 360) {
            throw ApiException.invalid("invalid", "max_term");
        }
        int grace = in.graceMonths() == null ? 0 : in.graceMonths();
        if (grace < 0 || grace >= minTerm) {
            throw ApiException.invalid("invalid", "grace_months");
        }
        BigDecimal fee = in.feePercent() == null ? BigDecimal.ZERO : in.feePercent();
        if (fee.signum() < 0 || fee.compareTo(new BigDecimal("20")) > 0) {
            throw ApiException.invalid("invalid", "fee_percent");
        }
        String status = in.status() == null || in.status().isBlank() ? "ACTIVE" : in.status().trim().toUpperCase(Locale.ROOT);
        if (!List.of("ACTIVE", "RETIRED").contains(status)) {
            throw ApiException.invalid("invalid", "status");
        }
        // GLs: each must be a postable RWF account of the right type; empty means the bank's lending GL.
        Map<String, String> gls = new LinkedHashMap<>();
        for (GlRole g : GL_ROLES) {
            String given = in.gls() == null ? null : in.gls().get(g.key());
            if (given == null || given.isBlank()) {
                gls.put(g.key(), null);
                continue;
            }
            List<Map<String, Object>> found = jdbc.queryForList("SELECT * FROM gl_accounts WHERE code = :c", Map.of("c", given.trim()));
            if (found.isEmpty() || !Boolean.TRUE.equals(found.get(0).get("postable")) || !Boolean.TRUE.equals(found.get(0).get("active"))) {
                throw ApiException.invalid("unknown_gl", "gls." + g.key());
            }
            if (!g.type().equals(found.get(0).get("type")) || !"RWF".equals(((String) found.get(0).get("currency")).trim())) {
                throw ApiException.invalid("wrong_gl_type_" + g.type().toLowerCase(Locale.ROOT), "gls." + g.key());
            }
            gls.put(g.key(), given.trim());
        }
        if (changing) {
            Map<String, Object> e = existing.get(0);
            Integer used = jdbc.queryForObject("SELECT count(*) FROM loans WHERE product_id = :p", Map.of("p", e.get("id")), Integer.class);
            for (GlRole g : GL_ROLES) {
                Object id = e.get(g.column());
                String was = id == null ? null : jdbc.queryForObject("SELECT code FROM gl_accounts WHERE id = :id", Map.of("id", id), String.class);
                if (used != null && used > 0 && !java.util.Objects.equals(was, gls.get(g.key()))) {
                    throw ApiException.invalid("gl_locked", "gls." + g.key());   // its loans' balances already sit on the old GL
                }
            }
        }
        List<Map<String, Object>> classes = in.classes() == null || in.classes().isEmpty() ? List.of() : checkClasses(in.classes());
        Map<String, Object> p = new LinkedHashMap<>();
        p.put("changing", changing);
        p.put("code", code);
        p.put("name", in.name().trim());
        p.put("method", method);
        p.put("interest_rate", rate.toPlainString());
        p.put("min_amount", min.toPlainString());
        p.put("max_amount", max.toPlainString());
        p.put("min_term", minTerm);
        p.put("max_term", maxTerm);
        p.put("grace_months", grace);
        p.put("fee_percent", fee.toPlainString());
        p.put("status", status);
        p.put("gls", gls);
        p.put("classes", classes);
        long own = gls.values().stream().filter(java.util.Objects::nonNull).count();
        String summary = (changing ? "Change loan product " : "Loan product ") + code + " " + in.name().trim() + ", " + rate.toPlainString() + "% "
                + method.toLowerCase(Locale.ROOT) + (own > 0 ? ", " + own + " own GLs" : "") + (classes.isEmpty() ? "" : ", own classes")
                + ("RETIRED".equals(status) ? ", retired" : "");
        return approvals.create(PRODUCT_KIND, summary, p, maker);
    }

    @Transactional
    public String approveProduct(JsonNode p) {
        String code = p.get("code").asText();
        boolean changing = p.has("changing") && p.get("changing").asBoolean();
        List<Map<String, Object>> existing = jdbc.queryForList("SELECT id FROM loan_products WHERE code = :c", Map.of("c", code));
        if (!changing && !existing.isEmpty()) {
            throw ApiException.conflict("duplicate_code");
        }
        UUID id = changing ? (UUID) existing.get(0).get("id") : UUID.randomUUID();
        MapSqlParameterSource q = new MapSqlParameterSource().addValue("id", id).addValue("code", code).addValue("name", p.get("name").asText())
                .addValue("method", p.get("method").asText()).addValue("rate", new BigDecimal(p.get("interest_rate").asText()))
                .addValue("min", new BigDecimal(p.get("min_amount").asText())).addValue("max", new BigDecimal(p.get("max_amount").asText()))
                .addValue("minTerm", p.get("min_term").asInt()).addValue("maxTerm", p.get("max_term").asInt())
                .addValue("grace", p.get("grace_months").asInt()).addValue("fee", new BigDecimal(p.get("fee_percent").asText()))
                .addValue("status", p.has("status") ? p.get("status").asText() : "ACTIVE");
        StringBuilder glSet = new StringBuilder();
        StringBuilder glCols = new StringBuilder();
        StringBuilder glVals = new StringBuilder();
        for (GlRole g : GL_ROLES) {
            JsonNode given = p.has("gls") ? p.get("gls").get(g.key()) : null;
            UUID glId = given == null || given.isNull() ? null
                    : jdbc.queryForObject("SELECT id FROM gl_accounts WHERE code = :c", Map.of("c", given.asText()), UUID.class);
            q.addValue(g.column(), glId);
            glSet.append(", ").append(g.column()).append(" = :").append(g.column());
            glCols.append(", ").append(g.column());
            glVals.append(", :").append(g.column());
        }
        if (changing) {
            jdbc.update("""
                    UPDATE loan_products SET name = :name, method = :method, interest_rate = :rate, min_amount = :min, max_amount = :max,
                        min_term = :minTerm, max_term = :maxTerm, grace_months = :grace, fee_percent = :fee, status = :status""" + glSet + " WHERE id = :id", q);
        } else {
            jdbc.update("""
                    INSERT INTO loan_products (id, code, name, method, interest_rate, min_amount, max_amount, min_term, max_term, grace_months,
                        fee_percent, status""" + glCols + ") VALUES (:id, :code, :name, :method, :rate, :min, :max, :minTerm, :maxTerm, :grace, :fee, :status"
                    + glVals + ")", q);
        }
        jdbc.update("DELETE FROM loan_product_classes WHERE product_id = :p", Map.of("p", id));
        if (p.has("classes")) {
            for (JsonNode c : p.get("classes")) {
                jdbc.update("INSERT INTO loan_product_classes (product_id, code, min_days_past_due, provision_percent) VALUES (:p, :c, :d, :r)",
                        new MapSqlParameterSource().addValue("p", id).addValue("c", c.get("code").asText()).addValue("d", c.get("min_days_past_due").asInt())
                                .addValue("r", new BigDecimal(c.get("provision_percent").asText())));
            }
        }
        audit.record(changing ? "loan_product.changed" : "loan_product.created", "loan_product", id, Map.of("code", code));
        return code;
    }

    /** The full set of classes, in order: Normal from 0 days, each later class starting later, rates 0 to 100%. */
    private List<Map<String, Object>> checkClasses(List<ClassIn> in) {
        List<Map<String, Object>> current = jdbc.queryForList("SELECT code FROM loan_classes ORDER BY min_days_past_due", Map.of());
        if (in.size() != current.size()) {
            throw ApiException.invalid("every_class_required", "classes");
        }
        List<Map<String, Object>> rows = new ArrayList<>();
        int previous = -1;
        for (int i = 0; i < in.size(); i++) {
            ClassIn c = in.get(i);
            if (c == null || !current.get(i).get("code").equals(c.code())) {
                throw ApiException.invalid("every_class_required", "classes");
            }
            int min = c.minDaysPastDue() == null ? -1 : c.minDaysPastDue();
            if (i == 0 ? min != 0 : min <= previous) {
                throw ApiException.invalid("days_must_increase", "min_days_past_due");
            }
            BigDecimal pct = c.provisionPercent();
            if (pct == null || pct.signum() < 0 || pct.compareTo(HUNDRED) > 0) {
                throw ApiException.invalid("invalid", "provision_percent");
            }
            previous = min;
            rows.add(Map.of("code", c.code(), "min_days_past_due", min, "provision_percent", pct.toPlainString()));
        }
        return rows;
    }

    /** A loan's classes: its product's own set if it has one, otherwise the bank's (names and non-performing from the bank's). */
    private List<Map<String, Object>> classesFor(Object product) {
        List<Map<String, Object>> own = jdbc.queryForList("""
                SELECT k.code, k.name, k.non_performing, c.min_days_past_due, c.provision_percent
                FROM loan_product_classes c JOIN loan_classes k ON k.code = c.code WHERE c.product_id = :p ORDER BY c.min_days_past_due
                """, Map.of("p", product));
        return own.isEmpty() ? classes() : own;
    }

    // ---- classes (days past due -> provision) --------------------------------------------------------------------

    public record ClassIn(String code, Integer minDaysPastDue, BigDecimal provisionPercent) {}

    public List<Map<String, Object>> classes() {
        return jdbc.queryForList("SELECT * FROM loan_classes ORDER BY min_days_past_due", Map.of());
    }

    @Transactional
    public UUID requestClasses(List<ClassIn> in, StaffPrincipal maker) {
        List<Map<String, Object>> current = classes();
        if (in == null || in.size() != current.size()) {
            throw ApiException.invalid("every_class_required", "classes");
        }
        List<Map<String, Object>> rows = new ArrayList<>();
        int previous = -1;
        StringBuilder summary = new StringBuilder("Loan classes:");
        for (int i = 0; i < in.size(); i++) {
            ClassIn c = in.get(i);
            String expected = (String) current.get(i).get("code");
            if (c == null || !expected.equals(c.code())) {
                throw ApiException.invalid("every_class_required", "classes");
            }
            int min = c.minDaysPastDue() == null ? -1 : c.minDaysPastDue();
            if (i == 0 ? min != 0 : min <= previous) {
                throw ApiException.invalid("days_must_increase", "min_days_past_due");
            }
            BigDecimal pct = c.provisionPercent();
            if (pct == null || pct.signum() < 0 || pct.compareTo(HUNDRED) > 0) {
                throw ApiException.invalid("invalid", "provision_percent");
            }
            previous = min;
            rows.add(Map.of("code", c.code(), "min_days_past_due", min, "provision_percent", pct.toPlainString()));
            summary.append(' ').append(c.code()).append(" from ").append(min).append("d ").append(pct.toPlainString()).append('%');
        }
        return approvals.create(CLASSES_KIND, summary.toString(), Map.of("classes", rows), maker);
    }

    @Transactional
    public String approveClasses(JsonNode p) {
        for (JsonNode c : p.get("classes")) {
            jdbc.update("UPDATE loan_classes SET min_days_past_due = :d, provision_percent = :p WHERE code = :c",
                    new MapSqlParameterSource().addValue("d", c.get("min_days_past_due").asInt())
                            .addValue("p", new BigDecimal(c.get("provision_percent").asText())).addValue("c", c.get("code").asText()));
        }
        audit.record("loan_classes.changed", "loan_classes", "all", Map.of());
        return "classes";
    }

    // ---- applying and approving ----------------------------------------------------------------------------------

    public record ApplyIn(UUID customerId, String productCode, UUID accountId, BigDecimal amount, Integer termMonths, String purpose, String sector) {}

    public static final List<String> SECTORS = List.of("AGRICULTURE", "MINING", "MANUFACTURING", "ENERGY_WATER", "CONSTRUCTION", "TRADE", "HOTELS",
            "TRANSPORT", "FINANCIAL", "REAL_ESTATE", "PUBLIC", "PERSONAL", "OTHER");

    public record PreviewIn(String productCode, BigDecimal amount, Integer termMonths) {}

    public Map<String, Object> preview(PreviewIn in) {
        Map<String, Object> p = product(in.productCode());
        BigDecimal amount = Money.positive(in.amount(), "amount");
        int term = in.termMonths() == null ? 0 : in.termMonths();
        checkLimits(p, amount, term);
        List<Schedule.Instalment> s = Schedule.build((String) p.get("method"), amount, (BigDecimal) p.get("interest_rate"), term,
                (Integer) p.get("grace_months"), days.current().date());
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("fee", fee(p, amount));
        out.put("total_interest", s.stream().map(Schedule.Instalment::interest).reduce(BigDecimal.ZERO, BigDecimal::add));
        out.put("schedule", s.stream().map(i -> Map.of("n", i.n(), "due_date", i.due(), "principal", i.principal(),
                "interest", i.interest(), "total", i.total())).toList());
        return out;
    }

    @Transactional
    public Map<String, Object> apply(ApplyIn in, StaffPrincipal maker) {
        if (in.customerId() == null) {
            throw ApiException.invalid("required", "customer_id");
        }
        List<Map<String, Object>> cs = jdbc.queryForList("SELECT * FROM customers WHERE id = :id", Map.of("id", in.customerId()));
        if (cs.isEmpty()) {
            throw ApiException.invalid("unknown_customer", "customer_id");
        }
        Map<String, Object> c = cs.get(0);
        if (!"ACTIVE".equals(c.get("status"))) {
            throw ApiException.conflict("customer_not_active");
        }
        Map<String, Object> p = product(in.productCode());
        BigDecimal amount = Money.positive(in.amount(), "amount");
        int term = in.termMonths() == null ? 0 : in.termMonths();
        checkLimits(p, amount, term);
        if (in.accountId() == null) {
            throw ApiException.invalid("required", "account_id");
        }
        List<Map<String, Object>> as = jdbc.queryForList("""
                SELECT a.id, a.number, a.customer_id, a.status, a.currency, p.line FROM accounts a JOIN products p ON p.id = a.product_id WHERE a.id = :id
                """, Map.of("id", in.accountId()));
        if (as.isEmpty() || !in.customerId().equals(as.get(0).get("customer_id")) || "FIXED_DEPOSIT".equals(as.get(0).get("line"))) {
            throw ApiException.invalid("not_customers_account", "account_id");
        }
        if (!"RWF".equals(((String) as.get(0).get("currency")).trim())) {
            throw ApiException.invalid("rwf_accounts_only", "account_id");
        }
        if (!"ACTIVE".equals(as.get(0).get("status"))) {
            throw ApiException.invalid("account_not_active", "account_id");
        }
        String purpose = in.purpose() == null ? "" : in.purpose().trim();
        if (purpose.isEmpty() || purpose.length() > 200) {
            throw ApiException.invalid("required", "purpose");
        }
        String sector = in.sector() == null || in.sector().isBlank() ? "OTHER" : in.sector().trim().toUpperCase(Locale.ROOT);
        if (!SECTORS.contains(sector)) {
            throw ApiException.invalid("invalid", "sector");
        }
        exposure.check(in.customerId(), amount);
        UUID id = UUID.randomUUID();
        String number = "LN" + jdbc.queryForObject("SELECT nextval('loan_number_seq')", Map.of(), Long.class);
        BigDecimal fee = fee(p, amount);
        jdbc.update("""
                INSERT INTO loans (id, number, customer_id, product_id, branch_id, account_id, principal, interest_rate, term_months, method,
                    grace_months, fee, purpose, status, created_by, sector)
                VALUES (:id, :number, :customer, :product, :branch, :account, :principal, :rate, :term, :method, :grace, :fee, :purpose, 'APPLIED', :by, :sector)
                """, new MapSqlParameterSource().addValue("id", id).addValue("number", number).addValue("customer", in.customerId())
                .addValue("product", p.get("id")).addValue("branch", c.get("branch_id")).addValue("account", in.accountId())
                .addValue("principal", amount).addValue("rate", p.get("interest_rate")).addValue("term", term)
                .addValue("method", p.get("method")).addValue("grace", p.get("grace_months")).addValue("fee", fee)
                .addValue("purpose", purpose).addValue("by", maker.id()).addValue("sector", sector));
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("loan_id", id.toString());
        payload.put("number", number);
        payload.put("customer", c.get("display_name") + " (" + c.get("number") + ")");
        payload.put("product", p.get("code") + " " + p.get("name"));
        payload.put("amount", amount.toPlainString());
        payload.put("term_months", term);
        payload.put("purpose", purpose);
        UUID approval = approvals.create(APPROVAL_KIND, cut("Loan " + number + " of " + Money.text(amount) + " RWF over " + term
                + " months for " + c.get("display_name") + " (" + p.get("name") + ")"), payload, maker);
        audit.record("loan.applied", "loan", id, Map.of("number", number, "amount", Money.text(amount)));
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("id", id);
        out.put("number", number);
        out.put("approval_id", approval);
        return out;
    }

    /** Approval disburses: principal into the account, fee out of it (deferred), schedule from today. */
    @Transactional
    public String approveLoan(JsonNode payload, StaffPrincipal checker) {
        UUID id = UUID.fromString(payload.get("loan_id").asText());
        Map<String, Object> l = loanForUpdate(id);
        if (!"APPLIED".equals(l.get("status"))) {
            throw ApiException.conflict("loan_not_applied");
        }
        LocalDate today = days.current().date();
        BigDecimal principal = (BigDecimal) l.get("principal");
        BigDecimal fee = (BigDecimal) l.get("fee");
        exposure.check((UUID) l.get("customer_id"), principal);
        UUID account = (UUID) l.get("account_id");
        String number = (String) l.get("number");
        List<Leg> legs = new ArrayList<>();
        legs.add(Leg.credit(account, principal, "Loan " + number + " disbursed"));
        List<GlLeg> gls = new ArrayList<>();
        gls.add(new GlLeg(gl(l.get("product_id"), LOANS), principal, null, "Loan " + number + " disbursed"));
        if (fee.signum() > 0) {
            legs.add(Leg.debit(account, fee, "Loan " + number + " arrangement fee"));
            gls.add(new GlLeg(gl(l.get("product_id"), DEFERRED_FEES), null, fee, "Loan " + number + " arrangement fee"));
        }
        LedgerService.Entry e = ledger.book(new Booking("Loan " + number + " disbursed", "LND", "LOAN", null, (UUID) l.get("branch_id"),
                (UUID) l.get("created_by"), checker.id(), null, legs, gls, true, null));
        List<Schedule.Instalment> s = Schedule.build((String) l.get("method"), principal, (BigDecimal) l.get("interest_rate"),
                (Integer) l.get("term_months"), (Integer) l.get("grace_months"), today);
        for (Schedule.Instalment i : s) {
            jdbc.update("INSERT INTO loan_schedule (loan_id, n, due_date, principal, interest) VALUES (:l, :n, :d, :p, :i)",
                    new MapSqlParameterSource().addValue("l", id).addValue("n", i.n()).addValue("d", i.due())
                            .addValue("p", i.principal()).addValue("i", i.interest()));
        }
        jdbc.update("""
                UPDATE loans SET status = 'ACTIVE', disbursed_on = :d, maturity_date = :m, outstanding = principal, deferred_fee = fee,
                    approved_by = :by WHERE id = :id
                """, new MapSqlParameterSource().addValue("d", today).addValue("m", s.get(s.size() - 1).due())
                .addValue("by", checker.id()).addValue("id", id));
        event(id, e.id(), "DISBURSEMENT", principal, null);
        if (fee.signum() > 0) {
            event(id, e.id(), "FEE", fee, "Arrangement fee, earned over the term");
        }
        audit.record("loan.disbursed", "loan", id, Map.of("number", number, "journal", e.ref()));
        return e.ref();
    }

    public void loanRejected(JsonNode payload) {
        collateral.releaseAll(UUID.fromString(payload.get("loan_id").asText()));
        jdbc.update("UPDATE loans SET status = 'REJECTED' WHERE id = :id AND status = 'APPLIED'",
                Map.of("id", UUID.fromString(payload.get("loan_id").asText())));
    }

    // ---- repaying ------------------------------------------------------------------------------------------------

    @Transactional
    public Map<String, Object> repay(UUID id, BigDecimal amount, StaffPrincipal maker) {
        Money.positive(amount, "amount");
        LedgerService.Entry e = collect(id, amount, days.current().date(), maker.id(), true, null, false);
        return Map.of("ref", e.ref());
    }

    private record Row(int n, LocalDate due, BigDecimal principal, BigDecimal interest, BigDecimal paidPrincipal,
                       BigDecimal paidInterest, boolean recognised, BigDecimal suspended) {
        BigDecimal unpaidPrincipal() {
            return principal.subtract(paidPrincipal);
        }

        BigDecimal unpaidInterest() {
            return interest.subtract(paidInterest);
        }
    }

    private List<Row> rows(UUID loan) {
        return jdbc.query("SELECT * FROM loan_schedule WHERE loan_id = :l ORDER BY n", Map.of("l", loan), (rs, i) -> new Row(rs.getInt("n"),
                rs.getObject("due_date", LocalDate.class), rs.getBigDecimal("principal"), rs.getBigDecimal("interest"),
                rs.getBigDecimal("paid_principal"), rs.getBigDecimal("paid_interest"), rs.getBoolean("interest_recognised"),
                rs.getBigDecimal("suspended")));
    }

    /** Whether the loan's class is non-performing: its interest goes to suspense (2460), not income, until paid. */
    private boolean nonPerforming(Object classCode) {
        Boolean npl = jdbc.queryForObject("SELECT non_performing FROM loan_classes WHERE code = :c", Map.of("c", classCode), Boolean.class);
        return Boolean.TRUE.equals(npl);
    }

    /** What is owed now: unpaid interest and principal of instalments due on or before {@code asOf}. */
    BigDecimal dueNow(UUID loan, LocalDate asOf) {
        return rows(loan).stream().filter(r -> !r.due().isAfter(asOf)).map(r -> r.unpaidInterest().add(r.unpaidPrincipal()))
                .reduce(BigDecimal.ZERO, BigDecimal::add);
    }

    /** Settles the loan today: what is due plus all principal not yet due (future interest is not charged). */
    BigDecimal payoff(UUID loan, LocalDate asOf) {
        return rows(loan).stream().map(r -> r.due().isAfter(asOf) ? r.unpaidPrincipal() : r.unpaidInterest().add(r.unpaidPrincipal()))
                .reduce(BigDecimal.ZERO, BigDecimal::add);
    }

    /**
     * Takes {@code amount} from the loan's account: due interest then due principal, oldest first, then principal of
     * future instalments from the last back. {@code customer} is false for the close-of-business collection.
     */
    LedgerService.Entry collect(UUID id, BigDecimal amount, LocalDate asOf, UUID maker, boolean customer, LocalDate closing, boolean dueOnly) {
        Map<String, Object> l = loanForUpdate(id);
        if (!"ACTIVE".equals(l.get("status"))) {
            throw ApiException.conflict("loan_not_active");
        }
        List<Row> rows = rows(id);
        BigDecimal owed = dueOnly ? dueNow(id, asOf) : payoff(id, asOf);
        if (amount.compareTo(owed) > 0) {
            throw ApiException.invalid(dueOnly ? "more_than_due" : "more_than_owed", "amount");
        }
        String number = (String) l.get("number");
        boolean npl = nonPerforming(l.get("class"));
        BigDecimal left = amount;
        BigDecimal toInterest = BigDecimal.ZERO;
        BigDecimal toPrincipal = BigDecimal.ZERO;
        BigDecimal recognise = BigDecimal.ZERO;
        BigDecimal recogniseSuspended = BigDecimal.ZERO;
        BigDecimal release = BigDecimal.ZERO;
        Map<Integer, BigDecimal[]> paid = new LinkedHashMap<>();   // n -> {principal, interest, suspended after}
        for (Row r : rows) {
            if (r.due().isAfter(asOf) || left.signum() == 0) {
                continue;
            }
            BigDecimal i = left.min(r.unpaidInterest());
            left = left.subtract(i);
            BigDecimal p = left.min(r.unpaidPrincipal());
            left = left.subtract(p);
            BigDecimal suspended = r.suspended();
            if (!r.recognised()) {
                if (npl) {
                    recogniseSuspended = recogniseSuspended.add(r.interest());
                    suspended = suspended.add(r.interest());
                } else {
                    recognise = recognise.add(r.interest());
                }
            }
            // Interest paid on a non-performing loan is earned when paid: out of suspense into income.
            BigDecimal freed = i.min(suspended);
            release = release.add(freed);
            paid.put(r.n(), new BigDecimal[] {p, i, suspended.subtract(freed)});
            toInterest = toInterest.add(i);
            toPrincipal = toPrincipal.add(p);
        }
        for (int k = rows.size() - 1; k >= 0 && left.signum() > 0; k--) {
            Row r = rows.get(k);
            if (!r.due().isAfter(asOf)) {
                break;
            }
            BigDecimal p = left.min(r.unpaidPrincipal());
            left = left.subtract(p);
            paid.put(r.n(), new BigDecimal[] {p, BigDecimal.ZERO, r.suspended()});
            toPrincipal = toPrincipal.add(p);
        }
        BigDecimal outstandingAfter = ((BigDecimal) l.get("outstanding")).subtract(toPrincipal);
        boolean closes = outstandingAfter.signum() == 0;
        BigDecimal deferred = (BigDecimal) l.get("deferred_fee");
        String narrative = "Loan " + number + " repayment";
        List<GlLeg> gls = new ArrayList<>();
        if (toPrincipal.signum() > 0) {
            gls.add(new GlLeg(gl(l.get("product_id"), LOANS), null, toPrincipal, narrative + " (principal)"));
        }
        if (toInterest.signum() > 0) {
            gls.add(new GlLeg(gl(l.get("product_id"), INTEREST_RECEIVABLE), null, toInterest, narrative + " (interest)"));
        }
        if (recognise.signum() > 0) {
            gls.add(new GlLeg(gl(l.get("product_id"), INTEREST_RECEIVABLE), recognise, null, "Loan " + number + " interest due"));
            gls.add(new GlLeg(gl(l.get("product_id"), INTEREST_INCOME), null, recognise, "Loan " + number + " interest due"));
        }
        if (recogniseSuspended.signum() > 0) {
            gls.add(new GlLeg(gl(l.get("product_id"), INTEREST_RECEIVABLE), recogniseSuspended, null, "Loan " + number + " interest due (in suspense)"));
            gls.add(new GlLeg(gl(l.get("product_id"), SUSPENSE), null, recogniseSuspended, "Loan " + number + " interest due (in suspense)"));
        }
        if (release.signum() > 0) {
            gls.add(new GlLeg(gl(l.get("product_id"), SUSPENSE), release, null, "Loan " + number + " suspended interest paid"));
            gls.add(new GlLeg(gl(l.get("product_id"), INTEREST_INCOME), null, release, "Loan " + number + " suspended interest paid"));
        }
        if (closes && deferred.signum() > 0) {
            gls.add(new GlLeg(gl(l.get("product_id"), DEFERRED_FEES), deferred, null, "Loan " + number + " fee earned on settlement"));
            gls.add(new GlLeg(gl(l.get("product_id"), FEES), null, deferred, "Loan " + number + " fee earned on settlement"));
        }
        LedgerService.Entry e = ledger.book(new Booking(narrative, "LNR", "LOAN", null, (UUID) l.get("branch_id"), maker, null, null,
                List.of(Leg.debit((UUID) l.get("account_id"), amount, narrative)), gls, customer, closing));
        for (Row r : rows) {
            BigDecimal[] pi = paid.get(r.n());
            boolean due = !r.due().isAfter(asOf);
            if (pi == null) {
                continue;
            }
            BigDecimal p = pi[0];
            BigDecimal i = pi[1];
            BigDecimal suspendedAfter = pi[2];
            boolean cancelInterest = !due && !r.recognised() && r.unpaidPrincipal().subtract(p).signum() == 0;
            jdbc.update("""
                    UPDATE loan_schedule SET paid_principal = paid_principal + :p, paid_interest = paid_interest + :i,
                        interest = CASE WHEN :cancel THEN paid_interest + :i ELSE interest END,
                        interest_recognised = interest_recognised OR :due, suspended = :s
                    WHERE loan_id = :l AND n = :n
                    """, new MapSqlParameterSource().addValue("p", p).addValue("i", i).addValue("cancel", cancelInterest).addValue("s", suspendedAfter)
                    .addValue("due", due).addValue("l", id).addValue("n", r.n()));
        }
        if (closes) {
            jdbc.update("UPDATE loan_schedule SET interest = paid_interest WHERE loan_id = :l AND due_date > :d AND NOT interest_recognised",
                    new MapSqlParameterSource().addValue("l", id).addValue("d", asOf));
        }
        jdbc.update("""
                UPDATE loans SET outstanding = :o, deferred_fee = CASE WHEN :closes THEN 0 ELSE deferred_fee END,
                    status = CASE WHEN :closes THEN 'CLOSED' ELSE status END, closed_on = CASE WHEN :closes THEN CAST(:d AS date) END
                WHERE id = :id
                """, new MapSqlParameterSource().addValue("o", outstandingAfter).addValue("closes", closes).addValue("d", asOf).addValue("id", id));
        if (recognise.add(recogniseSuspended).signum() > 0) {
            event(id, e.id(), "INTEREST_DUE", recognise.add(recogniseSuspended), recogniseSuspended.signum() > 0 ? "In suspense" : null);
        }
        if (release.signum() > 0) {
            event(id, e.id(), "SUSPENSE_RELEASED", release, "Interest paid, earned");
        }
        event(id, e.id(), "REPAYMENT", amount, "Principal " + Money.text(toPrincipal) + ", interest " + Money.text(toInterest));
        if (closes) {
            if (((BigDecimal) l.get("provision")).signum() > 0) {
                releaseProvision(l, closing);
            }
            collateral.releaseAll(id);
            audit.record("loan.closed", "loan", id, Map.of("number", number));
        }
        return e;
    }

    private void releaseProvision(Map<String, Object> l, LocalDate closing) {
        BigDecimal p = (BigDecimal) l.get("provision");
        String n = "Loan " + l.get("number") + " provision released";
        LedgerService.Entry e = ledger.book(new Booking(n, "LNR", "LOAN", null, (UUID) l.get("branch_id"), AccountLedger.SYSTEM, null, null,
                List.of(), List.of(new GlLeg(gl(l.get("product_id"), PROVISIONS), p, null, n), new GlLeg(gl(l.get("product_id"), PROVISION_EXPENSE), null, p, n)), false, closing));
        jdbc.update("UPDATE loans SET provision = 0 WHERE id = :id", Map.of("id", l.get("id")));
        event((UUID) l.get("id"), e.id(), "PROVISION", p.negate(), "Released");
    }

    // ---- close of business ---------------------------------------------------------------------------------------

    /** Interest of instalments falling due on {@code day}, and the matching share of the deferred fee, are earned. */
    int recogniseDue(LocalDate day, LocalDate closing) {
        List<Map<String, Object>> due = jdbc.queryForList("""
                SELECT s.loan_id, s.n, s.interest, s.interest_recognised, l.number, l.branch_id, l.product_id, k.non_performing,
                       (SELECT count(*) FROM loan_schedule x WHERE x.loan_id = s.loan_id AND x.n >= s.n) AS remaining
                FROM loan_schedule s JOIN loans l ON l.id = s.loan_id JOIN loan_classes k ON k.code = l.class
                WHERE l.status = 'ACTIVE' AND s.due_date <= :d AND NOT (s.interest_recognised AND s.fee_earned) ORDER BY l.number, s.n
                """, Map.of("d", day));
        for (Map<String, Object> r : due) {
            UUID loan = (UUID) r.get("loan_id");
            BigDecimal interest = Boolean.TRUE.equals(r.get("interest_recognised")) ? BigDecimal.ZERO : (BigDecimal) r.get("interest");
            BigDecimal deferred = (BigDecimal) jdbc.queryForObject("SELECT deferred_fee FROM loans WHERE id = :id", Map.of("id", loan), BigDecimal.class);
            long remaining = ((Number) r.get("remaining")).longValue();
            BigDecimal fee = remaining <= 1 ? deferred : deferred.divide(BigDecimal.valueOf(remaining), 2, RoundingMode.HALF_UP);
            String n = "Loan " + r.get("number") + " instalment " + r.get("n") + " due";
            List<GlLeg> gls = new ArrayList<>();
            boolean suspend = Boolean.TRUE.equals(r.get("non_performing"));
            if (interest.signum() > 0) {
                gls.add(new GlLeg(gl(r.get("product_id"), INTEREST_RECEIVABLE), interest, null, n));
                gls.add(new GlLeg(gl(r.get("product_id"), suspend ? SUSPENSE : INTEREST_INCOME), null, interest, n + (suspend ? " (in suspense)" : "")));
            }
            if (fee.signum() > 0) {
                gls.add(new GlLeg(gl(r.get("product_id"), DEFERRED_FEES), fee, null, n + " (fee earned)"));
                gls.add(new GlLeg(gl(r.get("product_id"), FEES), null, fee, n + " (fee earned)"));
            }
            jdbc.update("UPDATE loan_schedule SET interest_recognised = true, fee_earned = true, suspended = suspended + :s WHERE loan_id = :l AND n = :n",
                    Map.of("l", loan, "n", r.get("n"), "s", suspend ? interest : BigDecimal.ZERO));
            if (gls.isEmpty()) {
                continue;
            }
            LedgerService.Entry e = ledger.book(new Booking(n, "LNR", "LOAN", null, (UUID) r.get("branch_id"), AccountLedger.SYSTEM, null,
                    null, List.of(), gls, false, closing));
            jdbc.update("UPDATE loans SET deferred_fee = deferred_fee - :f WHERE id = :id", Map.of("f", fee, "id", loan));
            if (interest.signum() > 0) {
                event(loan, e.id(), "INTEREST_DUE", interest, "Instalment " + r.get("n") + (suspend ? ", in suspense" : ""));
            }
            if (fee.signum() > 0) {
                event(loan, e.id(), "FEE_EARNED", fee, "Instalment " + r.get("n"));
            }
        }
        return due.size();
    }

    /** Takes what is due from each loan's account, as far as its available balance allows. */
    int collectDue(LocalDate day, LocalDate closing) {
        List<Map<String, Object>> loans = jdbc.queryForList("""
                SELECT l.id, l.account_id, a.overdraft_limit FROM loans l JOIN accounts a ON a.id = l.account_id
                WHERE l.status = 'ACTIVE' AND a.status = 'ACTIVE' AND a.restriction NOT IN ('NO_DEBITS', 'ALL')
                  AND EXISTS (SELECT 1 FROM loan_schedule s WHERE s.loan_id = l.id AND s.due_date <= :d
                              AND s.paid_principal + s.paid_interest < s.principal + s.interest)
                ORDER BY l.number
                """, Map.of("d", day));
        int n = 0;
        for (Map<String, Object> r : loans) {
            UUID loan = (UUID) r.get("id");
            // Collected from the account's own funds, never by drawing on an overdraft.
            BigDecimal own = ledger.available((UUID) r.get("account_id")).subtract((BigDecimal) r.get("overdraft_limit")).max(BigDecimal.ZERO);
            BigDecimal take = own.min(dueNow(loan, day));
            if (take.signum() > 0) {
                collect(loan, take, day, AccountLedger.SYSTEM, false, closing, true);
                n++;
            }
        }
        return n;
    }

    /** Days past due from the oldest unpaid instalment, the class they give, and the provision the class needs. */
    int classify(LocalDate asOf, LocalDate closing) {
        List<Map<String, Object>> loans = jdbc.queryForList("""
                SELECT l.*, (SELECT min(s.due_date) FROM loan_schedule s WHERE s.loan_id = l.id AND s.due_date <= :d
                             AND s.paid_principal + s.paid_interest < s.principal + s.interest) AS oldest
                FROM loans l WHERE l.status = 'ACTIVE' ORDER BY l.number
                """, Map.of("d", asOf));
        int changed = 0;
        for (Map<String, Object> l : loans) {
            LocalDate oldest = l.get("oldest") == null ? null : ((java.sql.Date) l.get("oldest")).toLocalDate();
            int dpd = oldest == null ? 0 : (int) ChronoUnit.DAYS.between(oldest, asOf);
            List<Map<String, Object>> classes = classesFor(l.get("product_id"));
            Map<String, Object> cls = classes.get(0);
            for (Map<String, Object> c : classes) {
                if (dpd >= (Integer) c.get("min_days_past_due")) {
                    cls = c;
                }
            }
            BigDecimal target = ((BigDecimal) l.get("outstanding")).multiply((BigDecimal) cls.get("provision_percent"))
                    .divide(HUNDRED, 2, RoundingMode.HALF_UP);
            BigDecimal delta = target.subtract((BigDecimal) l.get("provision"));
            UUID id = (UUID) l.get("id");
            if (delta.signum() != 0) {
                String n = "Loan " + l.get("number") + " provision (" + cls.get("name") + ", " + dpd + " days past due)";
                BigDecimal abs = delta.abs();
                List<GlLeg> gls = delta.signum() > 0
                        ? List.of(new GlLeg(gl(l.get("product_id"), PROVISION_EXPENSE), abs, null, n), new GlLeg(gl(l.get("product_id"), PROVISIONS), null, abs, n))
                        : List.of(new GlLeg(gl(l.get("product_id"), PROVISIONS), abs, null, n), new GlLeg(gl(l.get("product_id"), PROVISION_EXPENSE), null, abs, n));
                LedgerService.Entry e = ledger.book(new Booking(n, "LNR", "LOAN", null, (UUID) l.get("branch_id"), AccountLedger.SYSTEM,
                        null, null, List.of(), gls, false, closing));
                event(id, e.id(), "PROVISION", delta, cls.get("name") + ", " + dpd + " days past due");
            }
            if (Boolean.TRUE.equals(cls.get("non_performing"))) {
                suspend(l, closing);
            }
            if (!cls.get("code").equals(l.get("class")) || delta.signum() != 0 || dpd != (Integer) l.get("days_past_due")) {
                if (!cls.get("code").equals(l.get("class"))) {
                    audit.record("loan.classified", "loan", id, Map.of("number", l.get("number"), "class", cls.get("code"), "days_past_due", dpd));
                }
                jdbc.update("UPDATE loans SET days_past_due = :d, class = :c, provision = :p WHERE id = :id",
                        new MapSqlParameterSource().addValue("d", dpd).addValue("c", cls.get("code")).addValue("p", target).addValue("id", id));
                changed++;
            }
        }
        return changed;
    }

    /** Loans and overdrafts as they stand at the end of {@code day}, kept so returns can be produced for past dates. */
    int snapshot(LocalDate day) {
        jdbc.update("DELETE FROM loan_snapshots WHERE business_date = :d", Map.of("d", day));
        jdbc.update("DELETE FROM overdraft_snapshots WHERE business_date = :d", Map.of("d", day));
        int n = jdbc.update("""
                INSERT INTO loan_snapshots (business_date, loan_id, customer_id, status, outstanding, days_past_due, class, provision, suspended, sector,
                    restructured)
                SELECT :d, l.id, l.customer_id, l.status, l.outstanding, l.days_past_due, l.class, l.provision,
                       coalesce((SELECT sum(s.suspended) FROM loan_schedule s WHERE s.loan_id = l.id), 0), l.sector, l.restructured
                FROM loans l WHERE l.status = 'ACTIVE'
                """, Map.of("d", day));
        jdbc.update("""
                INSERT INTO overdraft_snapshots (business_date, account_id, customer_id, overdraft_limit, balance)
                SELECT :d, a.id, a.customer_id, a.overdraft_limit, a.balance FROM accounts a WHERE a.overdraft_limit > 0 OR a.balance < 0
                """, Map.of("d", day));
        return n;
    }

    /** A non-performing loan's interest already in income but not paid is taken back out, into suspense. */
    private void suspend(Map<String, Object> l, LocalDate closing) {
        UUID id = (UUID) l.get("id");
        BigDecimal amount = jdbc.queryForObject("""
                SELECT coalesce(sum(interest - paid_interest - suspended), 0) FROM loan_schedule WHERE loan_id = :id AND interest_recognised
                """, Map.of("id", id), BigDecimal.class);
        if (amount.signum() <= 0) {
            return;
        }
        String n = "Loan " + l.get("number") + " non-performing: unpaid interest to suspense";
        LedgerService.Entry e = ledger.book(new Booking(n, "LNR", "LOAN", null, (UUID) l.get("branch_id"), AccountLedger.SYSTEM, null, null,
                List.of(), List.of(new GlLeg(gl(l.get("product_id"), INTEREST_INCOME), amount, null, n), new GlLeg(gl(l.get("product_id"), SUSPENSE), null, amount, n)), false, closing));
        jdbc.update("UPDATE loan_schedule SET suspended = interest - paid_interest WHERE loan_id = :id AND interest_recognised", Map.of("id", id));
        event(id, e.id(), "SUSPENDED", amount, "Unpaid interest out of income");
    }

    // ---- write-off -----------------------------------------------------------------------------------------------

    @Transactional
    public UUID requestWriteOff(UUID id, String reason, StaffPrincipal maker) {
        Map<String, Object> l = loan(id);
        if (!"ACTIVE".equals(l.get("status"))) {
            throw ApiException.conflict("loan_not_active");
        }
        if (reason == null || reason.isBlank() || reason.length() > 200) {
            throw ApiException.invalid("required", "reason");
        }
        return approvals.create(WRITE_OFF_KIND, cut("Write off loan " + l.get("number") + ", " + Money.text((BigDecimal) l.get("outstanding"))
                + " RWF outstanding, " + l.get("days_past_due") + " days past due: " + reason.trim()),
                Map.of("loan_id", id.toString(), "reason", reason.trim(), "outstanding", ((BigDecimal) l.get("outstanding")).toPlainString()), maker);
    }

    @Transactional
    public String approveWriteOff(JsonNode payload, UUID maker, StaffPrincipal checker) {
        UUID id = UUID.fromString(payload.get("loan_id").asText());
        Map<String, Object> l = loanForUpdate(id);
        if (!"ACTIVE".equals(l.get("status"))) {
            throw ApiException.conflict("loan_not_active");
        }
        BigDecimal principal = (BigDecimal) l.get("outstanding");
        BigDecimal interest = jdbc.queryForObject("""
                SELECT coalesce(sum(interest - paid_interest), 0) FROM loan_schedule WHERE loan_id = :id AND interest_recognised
                """, Map.of("id", id), BigDecimal.class);
        // Interest held in suspense was never income: it is simply cleared. The rest is a loss, met first by the provision.
        BigDecimal suspendedTotal = jdbc.queryForObject("SELECT coalesce(sum(suspended), 0) FROM loan_schedule WHERE loan_id = :id",
                Map.of("id", id), BigDecimal.class);
        BigDecimal earned = interest.subtract(suspendedTotal);
        BigDecimal provision = ((BigDecimal) l.get("provision")).min(principal.add(earned));
        BigDecimal expense = principal.add(earned).subtract(provision);
        BigDecimal deferred = (BigDecimal) l.get("deferred_fee");
        String n = "Loan " + l.get("number") + " written off";
        List<GlLeg> gls = new ArrayList<>();
        if (principal.signum() > 0) {
            gls.add(new GlLeg(gl(l.get("product_id"), LOANS), null, principal, n));
        }
        if (interest.signum() > 0) {
            gls.add(new GlLeg(gl(l.get("product_id"), INTEREST_RECEIVABLE), null, interest, n));
        }
        if (suspendedTotal.signum() > 0) {
            gls.add(new GlLeg(gl(l.get("product_id"), SUSPENSE), suspendedTotal, null, n + " (interest in suspense)"));
        }
        if (provision.signum() > 0) {
            gls.add(new GlLeg(gl(l.get("product_id"), PROVISIONS), provision, null, n));
        }
        if (expense.signum() > 0) {
            gls.add(new GlLeg(gl(l.get("product_id"), PROVISION_EXPENSE), expense, null, n));
        }
        BigDecimal leftover = ((BigDecimal) l.get("provision")).subtract(provision);
        if (leftover.signum() > 0) {
            gls.add(new GlLeg(gl(l.get("product_id"), PROVISIONS), leftover, null, n + " (provision released)"));
            gls.add(new GlLeg(gl(l.get("product_id"), PROVISION_EXPENSE), null, leftover, n + " (provision released)"));
        }
        if (deferred.signum() > 0) {
            gls.add(new GlLeg(gl(l.get("product_id"), DEFERRED_FEES), deferred, null, n + " (fee)"));
            gls.add(new GlLeg(gl(l.get("product_id"), FEES), null, deferred, n + " (fee)"));
        }
        if (gls.isEmpty()) {
            throw ApiException.conflict("nothing_to_write_off");
        }
        LedgerService.Entry e = ledger.book(new Booking(n, "LNR", "LOAN", null, (UUID) l.get("branch_id"), maker, checker.id(), null,
                List.of(), gls, false, null));
        jdbc.update("""
                UPDATE loans SET status = 'WRITTEN_OFF', outstanding = 0, provision = 0, deferred_fee = 0, closed_on = :d WHERE id = :id
                """, new MapSqlParameterSource().addValue("d", days.current().date()).addValue("id", id));
        jdbc.update("UPDATE loan_schedule SET suspended = 0 WHERE loan_id = :id", Map.of("id", id));
        event(id, e.id(), "WRITE_OFF", principal.add(interest), payload.get("reason").asText());
        audit.record("loan.written_off", "loan", id, Map.of("number", l.get("number"), "journal", e.ref()));
        return e.ref();
    }

    // ---- restructuring --------------------------------------------------------------------------------------------

    public record RestructureIn(BigDecimal interestRate, Integer termMonths, Integer graceMonths, String reason) {}

    /**
     * New terms for a borrower in difficulty: the principal still owed (overdue principal included) is spread over a
     * new term at a new rate, from today. Interest already due stays due. The loan is marked restructured for good.
     */
    @Transactional
    public UUID requestRestructure(UUID id, RestructureIn in, StaffPrincipal maker) {
        Map<String, Object> l = loanForUpdate(id);
        if (!"ACTIVE".equals(l.get("status"))) {
            throw ApiException.conflict("loan_not_active");
        }
        BigDecimal rate = in.interestRate();
        if (rate == null || rate.signum() < 0 || rate.compareTo(HUNDRED) > 0) {
            throw ApiException.invalid("invalid_rate", "interest_rate");
        }
        int term = in.termMonths() == null ? 0 : in.termMonths();
        int grace = in.graceMonths() == null ? 0 : in.graceMonths();
        if (term < 1 || term > 360) {
            throw ApiException.invalid("invalid_term", "term_months");
        }
        if (grace < 0 || grace >= term) {
            throw ApiException.invalid("invalid_grace", "grace_months");
        }
        if (in.reason() == null || in.reason().isBlank()) {
            throw ApiException.invalid("required", "reason");
        }
        Integer pending = jdbc.queryForObject("""
                SELECT count(*) FROM approvals WHERE kind = :k AND status = 'PENDING' AND payload ->> 'loan_id' = :id
                """, Map.of("k", RESTRUCTURE_KIND, "id", id.toString()), Integer.class);
        if (pending != null && pending > 0) {
            throw ApiException.conflict("restructure_pending");
        }
        BigDecimal outstanding = (BigDecimal) l.get("outstanding");
        List<Schedule.Instalment> s = Schedule.build((String) l.get("method"), outstanding, rate, term, grace, days.current().date());
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("loan_id", id.toString());
        payload.put("number", l.get("number"));
        payload.put("outstanding", outstanding.toPlainString());
        payload.put("interest_rate", rate.toPlainString());
        payload.put("term_months", term);
        payload.put("grace_months", grace);
        payload.put("first_instalment", s.get(0).total().toPlainString());
        payload.put("reason", in.reason().trim());
        return approvals.create(RESTRUCTURE_KIND, cut("Restructure loan " + l.get("number") + ": " + Money.text(outstanding) + " RWF over "
                + term + " months at " + rate.stripTrailingZeros().toPlainString() + "% (was " + ((BigDecimal) l.get("interest_rate"))
                .stripTrailingZeros().toPlainString() + "%): " + in.reason().trim()), payload, maker);
    }

    @Transactional
    public String approveRestructure(JsonNode p) {
        UUID id = UUID.fromString(p.get("loan_id").asText());
        Map<String, Object> l = loanForUpdate(id);
        if (!"ACTIVE".equals(l.get("status"))) {
            throw ApiException.conflict("loan_not_active");
        }
        LocalDate today = days.current().date();
        BigDecimal rate = new BigDecimal(p.get("interest_rate").asText());
        int term = p.get("term_months").asInt();
        BigDecimal outstanding = (BigDecimal) l.get("outstanding");
        // The old instalments keep what was paid and the interest already due; their unpaid principal moves to the new ones.
        jdbc.update("""
                UPDATE loan_schedule SET principal = paid_principal,
                    interest = CASE WHEN due_date > :d AND NOT interest_recognised THEN paid_interest ELSE interest END,
                    interest_recognised = interest_recognised OR due_date > :d, fee_earned = fee_earned OR due_date > :d
                WHERE loan_id = :l
                """, new MapSqlParameterSource().addValue("l", id).addValue("d", today));
        Integer last = jdbc.queryForObject("SELECT coalesce(max(n), 0) FROM loan_schedule WHERE loan_id = :l", Map.of("l", id), Integer.class);
        List<Schedule.Instalment> s = Schedule.build((String) l.get("method"), outstanding, rate, term, p.get("grace_months").asInt(), today);
        for (Schedule.Instalment i : s) {
            jdbc.update("INSERT INTO loan_schedule (loan_id, n, due_date, principal, interest) VALUES (:l, :n, :d, :p, :i)",
                    new MapSqlParameterSource().addValue("l", id).addValue("n", last + i.n()).addValue("d", i.due())
                            .addValue("p", i.principal()).addValue("i", i.interest()));
        }
        jdbc.update("""
                UPDATE loans SET interest_rate = :r, term_months = :t, maturity_date = :m, restructured = true, restructured_on = :d,
                    restructure_count = restructure_count + 1 WHERE id = :id
                """, new MapSqlParameterSource().addValue("r", rate).addValue("t", term).addValue("m", s.get(s.size() - 1).due())
                .addValue("d", today).addValue("id", id));
        audit.record("loan.restructured", "loan", id, Map.of("number", l.get("number"), "rate", rate.toPlainString(), "term", term));
        return (String) l.get("number");
    }

    // ---- reading -------------------------------------------------------------------------------------------------

    public List<Map<String, Object>> list(UUID customer, String status, String q) {
        MapSqlParameterSource p = new MapSqlParameterSource().addValue("c", customer).addValue("s", status == null || status.isBlank() ? null : status)
                .addValue("q", q == null || q.isBlank() ? null : "%" + q.trim().toLowerCase(Locale.ROOT) + "%");
        return jdbc.queryForList("""
                SELECT l.id, l.number, l.status, l.principal, l.outstanding, l.interest_rate, l.term_months, l.disbursed_on, l.maturity_date,
                       l.days_past_due, l.class, l.provision, l.restructured, c.display_name AS customer, c.number AS customer_number, p.code AS product
                FROM loans l JOIN customers c ON c.id = l.customer_id JOIN loan_products p ON p.id = l.product_id
                WHERE (CAST(:c AS uuid) IS NULL OR l.customer_id = :c) AND (CAST(:s AS text) IS NULL OR l.status = :s)
                  AND (CAST(:q AS text) IS NULL OR lower(c.display_name) LIKE :q OR lower(l.number) LIKE :q)
                ORDER BY l.created_at DESC LIMIT 200
                """, p);
    }

    public Map<String, Object> get(UUID id) {
        Map<String, Object> l = new LinkedHashMap<>(jdbc.queryForList("""
                SELECT l.*, c.display_name AS customer, c.number AS customer_number, p.code AS product, p.name AS product_name,
                       a.number AS account_number, k.name AS class_name
                FROM loans l JOIN customers c ON c.id = l.customer_id JOIN loan_products p ON p.id = l.product_id
                JOIN accounts a ON a.id = l.account_id JOIN loan_classes k ON k.code = l.class WHERE l.id = :id
                """, Map.of("id", id)).stream().findFirst().orElseThrow(ApiException::notFound));
        LocalDate today = days.current().date();
        l.put("schedule", jdbc.queryForList("SELECT * FROM loan_schedule WHERE loan_id = :id ORDER BY n", Map.of("id", id)));
        l.put("events", jdbc.queryForList("""
                SELECT e.kind, e.amount, e.note, e.created_at, j.ref, j.business_date FROM loan_events e JOIN journal_entries j ON j.id = e.journal_id
                WHERE e.loan_id = :id ORDER BY e.id
                """, Map.of("id", id)));
        boolean active = "ACTIVE".equals(l.get("status"));
        l.put("due_now", active ? dueNow(id, today) : BigDecimal.ZERO);
        l.put("payoff", active ? payoff(id, today) : BigDecimal.ZERO);
        l.put("suspended", jdbc.queryForObject("SELECT coalesce(sum(suspended), 0) FROM loan_schedule WHERE loan_id = :id", Map.of("id", id), BigDecimal.class));
        l.put("collateral", collateral.of(id));
        l.putAll(collateral.cover(id, active ? (BigDecimal) l.get("outstanding") : null));
        return l;
    }

    /** The book by class: how many loans, what they owe, and what is provided against them. */
    public Map<String, Object> portfolio() {
        List<Map<String, Object>> rows = jdbc.queryForList("""
                SELECT k.code, k.name, k.min_days_past_due, k.provision_percent, count(l.id) AS loans,
                       coalesce(sum(l.outstanding), 0) AS outstanding, coalesce(sum(l.provision), 0) AS provision
                FROM loan_classes k LEFT JOIN loans l ON l.class = k.code AND l.status = 'ACTIVE'
                GROUP BY k.code, k.name, k.min_days_past_due, k.provision_percent ORDER BY k.min_days_past_due
                """, Map.of());
        BigDecimal outstanding = BigDecimal.ZERO;
        BigDecimal npl = BigDecimal.ZERO;
        BigDecimal provision = BigDecimal.ZERO;
        for (Map<String, Object> r : rows) {
            BigDecimal o = (BigDecimal) r.get("outstanding");
            outstanding = outstanding.add(o);
            provision = provision.add((BigDecimal) r.get("provision"));
            if (List.of("SUBSTANDARD", "DOUBTFUL", "LOSS").contains(r.get("code"))) {
                npl = npl.add(o);
            }
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("classes", rows);
        out.put("outstanding", outstanding);
        out.put("provision", provision);
        out.put("non_performing", npl);
        out.put("npl_ratio", outstanding.signum() == 0 ? BigDecimal.ZERO : npl.multiply(HUNDRED).divide(outstanding, 2, RoundingMode.HALF_UP));
        return out;
    }

    // ---- helpers -------------------------------------------------------------------------------------------------

    private Map<String, Object> product(String code) {
        List<Map<String, Object>> found = jdbc.queryForList("SELECT * FROM loan_products WHERE code = :c",
                Map.of("c", code == null ? "" : code.trim().toUpperCase(Locale.ROOT)));
        if (found.isEmpty() || !"ACTIVE".equals(found.get(0).get("status"))) {
            throw ApiException.invalid("unknown_product", "product_code");
        }
        return found.get(0);
    }

    private static void checkLimits(Map<String, Object> p, BigDecimal amount, int term) {
        if (amount.compareTo((BigDecimal) p.get("min_amount")) < 0 || amount.compareTo((BigDecimal) p.get("max_amount")) > 0) {
            throw ApiException.invalid("outside_product_limits", "amount");
        }
        if (term < (Integer) p.get("min_term") || term > (Integer) p.get("max_term")) {
            throw ApiException.invalid("outside_product_limits", "term_months");
        }
    }

    private static BigDecimal fee(Map<String, Object> p, BigDecimal amount) {
        return amount.multiply((BigDecimal) p.get("fee_percent")).divide(HUNDRED, 2, RoundingMode.HALF_UP);
    }

    private Map<String, Object> loan(UUID id) {
        return jdbc.queryForList("SELECT * FROM loans WHERE id = :id", Map.of("id", id)).stream().findFirst().orElseThrow(ApiException::notFound);
    }

    private Map<String, Object> loanForUpdate(UUID id) {
        return jdbc.queryForList("SELECT * FROM loans WHERE id = :id FOR UPDATE", Map.of("id", id)).stream().findFirst()
                .orElseThrow(ApiException::notFound);
    }

    private UUID gl(String code) {
        return jdbc.queryForObject("SELECT id FROM gl_accounts WHERE code = :c", Map.of("c", code), UUID.class);
    }

    /** The product's own GL for this role (named by the bank's default code), or the bank's. */
    private UUID gl(Object product, String code) {
        GlRole role = GL_ROLES.stream().filter(g -> g.defaultCode().equals(code)).findFirst().orElseThrow();
        UUID own = jdbc.queryForObject("SELECT " + role.column() + " FROM loan_products WHERE id = :p", Map.of("p", product), UUID.class);
        return own != null ? own : gl(code);
    }

    private boolean exists(String sql, String value) {
        Integer n = jdbc.queryForObject(sql, Map.of("c", value), Integer.class);
        return n != null && n > 0;
    }

    private void event(UUID loan, long journal, String kind, BigDecimal amount, String note) {
        jdbc.update("INSERT INTO loan_events (loan_id, journal_id, kind, amount, note) VALUES (:l, :j, :k, :a, :n)",
                new MapSqlParameterSource().addValue("l", loan).addValue("j", journal).addValue("k", kind).addValue("a", amount)
                        .addValue("n", note == null ? null : cut(note)));
    }

    private static String cut(String s) {
        return s.length() > 200 ? s.substring(0, 200) : s;
    }
}
