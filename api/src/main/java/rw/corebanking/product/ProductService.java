package rw.corebanking.product;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import rw.corebanking.approval.ApprovalService;
import rw.corebanking.audit.AuditService;
import rw.corebanking.common.ApiException;
import rw.corebanking.config.CoreProperties;
import rw.corebanking.security.StaffPrincipal;

/**
 * The product builder. A product (current, savings or fixed deposit) is put together from parts: its account (currency,
 * the GL that holds its balances, minimum balance and opening amount), interest (rate, the GL that pays it, when it is
 * added to the balance), the term of a deposit, dormancy, and its charges. Charges are defined once and attached to
 * products. Every new or changed product or charge waits for a second person in finance.
 */
@Service
public class ProductService {

    public static final String PRODUCT_KIND = "PRODUCT_SETUP";
    public static final String CHARGE_KIND = "CHARGE_SETUP";

    private final NamedParameterJdbcTemplate jdbc;
    private final ApprovalService approvals;
    private final AuditService audit;
    private final ObjectMapper json;
    private final CoreProperties props;

    public ProductService(NamedParameterJdbcTemplate jdbc, ApprovalService approvals, AuditService audit, ObjectMapper json,
                          CoreProperties props) {
        this.jdbc = jdbc;
        this.approvals = approvals;
        this.audit = audit;
        this.json = json;
        this.props = props;
    }

    public record ChargeIn(String code, String name, String kind, String event, BigDecimal flatAmount, BigDecimal percent,
                           BigDecimal minAmount, BigDecimal maxAmount, String incomeGlCode, Boolean active) {}

    public record ProductIn(String code, String name, String line, String balanceGlCode, String interestGlCode,
                            BigDecimal interestRate, String capitalise, BigDecimal minBalance, BigDecimal minOpening,
                            Integer dormantAfterDays, Integer termDays, List<String> chargeCodes, String status, String currency,
                            String tierMethod, List<TierIn> tiers) {}

    public record TierIn(BigDecimal fromBalance, BigDecimal rate) {}

    // ---- charges ---------------------------------------------------------------------------------------------

    @Transactional
    public UUID requestCharge(UUID id, ChargeIn in, StaffPrincipal maker) {
        Map<String, Object> c = checkCharge(id, in);
        Map<String, Object> payload = new LinkedHashMap<>(c);
        payload.put("id", id == null ? null : id.toString());
        return approvals.create(CHARGE_KIND, (id == null ? "New charge " : "Change to charge ") + c.get("code") + ": " + c.get("name")
                + " (" + describe(c) + ")", payload, maker);
    }

    private Map<String, Object> checkCharge(UUID id, ChargeIn in) {
        String code = code(in.code());
        String kind = upper(in.kind());
        if (!kind.equals("MONTHLY") && !kind.equals("TRANSACTION")) {
            throw ApiException.invalid("invalid", "kind");
        }
        String event = kind.equals("TRANSACTION") ? upper(in.event()) : null;
        if (event != null && !event.equals("TRANSFER_OUT") && !event.equals("WITHDRAWAL")) {
            throw ApiException.invalid("invalid", "event");
        }
        BigDecimal flat = amount(in.flatAmount(), "flat_amount");
        BigDecimal pct = in.percent() == null ? BigDecimal.ZERO : in.percent();
        if (pct.signum() < 0 || pct.compareTo(new BigDecimal("100")) > 0 || pct.stripTrailingZeros().scale() > 4) {
            throw ApiException.invalid("invalid_percent", "percent");
        }
        if (flat.signum() == 0 && pct.signum() == 0) {
            throw ApiException.invalid("charge_is_zero", "flat_amount");
        }
        BigDecimal min = in.minAmount() == null ? null : amount(in.minAmount(), "min_amount");
        BigDecimal max = in.maxAmount() == null ? null : amount(in.maxAmount(), "max_amount");
        if (min != null && max != null && min.compareTo(max) > 0) {
            throw ApiException.invalid("min_above_max", "min_amount");
        }
        UUID gl = gl(in.incomeGlCode(), "INCOME", "income_gl_code", false);
        if (id == null && exists("SELECT count(*) FROM charges WHERE code = :c", code)) {
            throw ApiException.conflict("code_taken");
        }
        Map<String, Object> c = new LinkedHashMap<>();
        c.put("code", code);
        c.put("name", required(in.name(), "name"));
        c.put("kind", kind);
        c.put("event", event);
        c.put("flat_amount", flat.toPlainString());
        c.put("percent", pct.toPlainString());
        c.put("min_amount", min == null ? null : min.toPlainString());
        c.put("max_amount", max == null ? null : max.toPlainString());
        c.put("income_gl_id", gl.toString());
        c.put("income_gl_code", in.incomeGlCode().trim());
        c.put("active", in.active() == null || in.active());
        return c;
    }

    @Transactional
    public String applyCharge(JsonNode p) {
        MapSqlParameterSource s = new MapSqlParameterSource().addValue("code", p.get("code").asText()).addValue("name", p.get("name").asText())
                .addValue("kind", p.get("kind").asText()).addValue("event", text(p.get("event")))
                .addValue("flat", new BigDecimal(p.get("flat_amount").asText())).addValue("pct", new BigDecimal(p.get("percent").asText()))
                .addValue("min", dec(p.get("min_amount"))).addValue("max", dec(p.get("max_amount")))
                .addValue("gl", UUID.fromString(p.get("income_gl_id").asText())).addValue("active", p.get("active").asBoolean());
        String id = text(p.get("id"));
        if (id == null) {
            s.addValue("id", UUID.randomUUID());
            jdbc.update("""
                    INSERT INTO charges (id, code, name, kind, event, flat_amount, percent, min_amount, max_amount, income_gl_id, active)
                    VALUES (:id, :code, :name, :kind, :event, :flat, :pct, :min, :max, :gl, :active)
                    """, s);
        } else {
            s.addValue("id", UUID.fromString(id));
            jdbc.update("""
                    UPDATE charges SET name = :name, kind = :kind, event = :event, flat_amount = :flat, percent = :pct, min_amount = :min,
                        max_amount = :max, income_gl_id = :gl, active = :active WHERE id = :id
                    """, s);
        }
        audit.record(id == null ? "charge.created" : "charge.changed", "charge", p.get("code").asText(), Map.of("definition", p));
        return p.get("code").asText();
    }

    /** What a charge comes to on an amount: flat plus percent, kept between its minimum and maximum. */
    public static BigDecimal fee(BigDecimal flat, BigDecimal percent, BigDecimal min, BigDecimal max, BigDecimal on) {
        BigDecimal f = flat.add(on == null ? BigDecimal.ZERO : on.multiply(percent).divide(new BigDecimal("100"), 2, RoundingMode.HALF_UP));
        if (min != null && f.compareTo(min) < 0) {
            f = min;
        }
        if (max != null && f.compareTo(max) > 0) {
            f = max;
        }
        return f.setScale(2, RoundingMode.HALF_UP);
    }

    /**
     * A charge on an account in {@code currency}: its flat amount, minimum and maximum are set in RWF and converted at
     * the day's mid rate; the percentage applies to the amount in the account's currency. Returned in that currency.
     */
    public static BigDecimal feeIn(rw.corebanking.fx.Rates rates, String currency, Map<String, Object> c, BigDecimal on, java.time.LocalDate day) {
        BigDecimal flat = (BigDecimal) c.get("flat_amount");
        BigDecimal min = (BigDecimal) c.get("min_amount");
        BigDecimal max = (BigDecimal) c.get("max_amount");
        if (rates.foreign(currency)) {
            flat = rates.fromBase(currency, flat, day);
            min = rates.fromBase(currency, min, day);
            max = rates.fromBase(currency, max, day);
        }
        return fee(flat, (BigDecimal) c.get("percent"), min, max, on);
    }

    // ---- products --------------------------------------------------------------------------------------------

    @Transactional
    public UUID requestProduct(UUID id, ProductIn in, StaffPrincipal maker) {
        String code = code(in.code());
        String line = upper(in.line());
        if (!List.of("CURRENT", "SAVINGS", "FIXED_DEPOSIT").contains(line)) {
            throw ApiException.invalid("invalid", "line");
        }
        if (id != null) {
            String was = jdbc.queryForObject("SELECT line FROM products WHERE id = :id", Map.of("id", id), String.class);
            if (!line.equals(was)) {
                throw ApiException.invalid("line_cannot_change", "line");
            }
        } else if (exists("SELECT count(*) FROM products WHERE code = :c", code)) {
            throw ApiException.conflict("code_taken");
        }
        UUID balanceGl = gl(in.balanceGlCode(), "LIABILITY", "balance_gl_code", true);
        String currency = in.currency() == null || in.currency().isBlank() ? props.baseCurrency() : upper(in.currency());
        if (!exists("SELECT count(*) FROM currencies WHERE code = :c AND active", currency)) {
            throw ApiException.invalid("unknown_currency", "currency");
        }
        if (id != null) {
            String was = jdbc.queryForObject("SELECT currency FROM products WHERE id = :id", Map.of("id", id), String.class);
            if (!currency.equals(was.trim())) {
                throw ApiException.invalid("currency_cannot_change", "currency");
            }
        }
        String glCurrency = jdbc.queryForObject("SELECT currency FROM gl_accounts WHERE id = :id", Map.of("id", balanceGl), String.class);
        if (!currency.equals(glCurrency.trim())) {
            throw ApiException.invalid("gl_currency_mismatch", "balance_gl_code");
        }
        boolean foreign = !currency.equals(props.baseCurrency());
        // Foreign-currency products may be fixed deposits and carry charges (set in RWF, converted at the mid rate).
        String tierMethod = in.tierMethod() == null || in.tierMethod().isBlank() ? "NONE" : upper(in.tierMethod());
        if (!List.of("NONE", "LEVEL", "BAND").contains(tierMethod)) {
            throw ApiException.invalid("invalid", "tier_method");
        }
        List<Map<String, String>> tiers = new java.util.ArrayList<>();
        if (!tierMethod.equals("NONE")) {
            if (line.equals("FIXED_DEPOSIT")) {
                throw ApiException.invalid("no_tiers_on_deposits", "tier_method");
            }
            if (in.tiers() == null || in.tiers().isEmpty() || in.tiers().size() > 10) {
                throw ApiException.invalid("tiers_required", "tiers");
            }
            BigDecimal previous = null;
            for (int i = 0; i < in.tiers().size(); i++) {
                TierIn t = in.tiers().get(i);
                if (t == null || t.fromBalance() == null || t.rate() == null) {
                    throw ApiException.invalid("required", "tiers." + i);
                }
                if (i == 0 ? t.fromBalance().signum() != 0 : t.fromBalance().compareTo(previous) <= 0) {
                    throw ApiException.invalid("tiers_must_rise_from_zero", "tiers." + i + ".from_balance");
                }
                if (t.rate().signum() < 0 || t.rate().compareTo(new BigDecimal("100")) > 0 || t.rate().stripTrailingZeros().scale() > 4) {
                    throw ApiException.invalid("invalid_rate", "tiers." + i + ".rate");
                }
                previous = t.fromBalance();
                tiers.add(Map.of("from_balance", t.fromBalance().setScale(2, RoundingMode.HALF_UP).toPlainString(), "rate", t.rate().toPlainString()));
            }
            if (interestGlCodeMissing(in)) {
                throw ApiException.invalid("interest_gl_required", "interest_gl_code");
            }
        }
        BigDecimal rate = in.interestRate() == null ? BigDecimal.ZERO : in.interestRate();
        if (rate.signum() < 0 || rate.compareTo(new BigDecimal("100")) > 0 || rate.stripTrailingZeros().scale() > 4) {
            throw ApiException.invalid("invalid_rate", "interest_rate");
        }
        UUID interestGl = in.interestGlCode() == null || in.interestGlCode().isBlank() ? null
                : gl(in.interestGlCode(), "EXPENSE", "interest_gl_code", false);
        if (rate.signum() > 0 && interestGl == null) {
            throw ApiException.invalid("interest_gl_required", "interest_gl_code");
        }
        String capitalise = in.capitalise() == null ? (line.equals("FIXED_DEPOSIT") ? "AT_MATURITY" : "MONTHLY") : upper(in.capitalise());
        if (!List.of("MONTHLY", "AT_MATURITY", "NONE").contains(capitalise)
                || (capitalise.equals("AT_MATURITY") != line.equals("FIXED_DEPOSIT"))) {
            throw ApiException.invalid("invalid_capitalise", "capitalise");
        }
        Integer term = in.termDays();
        if (line.equals("FIXED_DEPOSIT") && (term == null || term < 7 || term > 3660)) {
            throw ApiException.invalid("term_required", "term_days");
        }
        if (in.dormantAfterDays() != null && (in.dormantAfterDays() < 30 || in.dormantAfterDays() > 3660)) {
            throw ApiException.invalid("invalid_dormancy", "dormant_after_days");
        }
        List<String> charges = in.chargeCodes() == null ? List.of() : in.chargeCodes().stream().map(this::code).distinct().toList();
        List<String> chargeIds = charges.stream().map(c -> jdbc.query("SELECT id FROM charges WHERE code = :c AND active",
                Map.of("c", c), (rs, i) -> rs.getString(1)).stream().findFirst()
                .orElseThrow(() -> ApiException.invalid("unknown_charge", "charge_codes"))).toList();
        String status = in.status() == null ? "ACTIVE" : upper(in.status());
        if (!status.equals("ACTIVE") && !status.equals("RETIRED")) {
            throw ApiException.invalid("invalid", "status");
        }
        Map<String, Object> p = new LinkedHashMap<>();
        p.put("id", id == null ? null : id.toString());
        p.put("code", code);
        p.put("name", required(in.name(), "name"));
        p.put("line", line);
        p.put("currency", currency);
        p.put("tier_method", tierMethod);
        p.put("tiers", tiers);
        p.put("balance_gl_id", balanceGl.toString());
        p.put("balance_gl_code", in.balanceGlCode().trim());
        p.put("interest_gl_id", interestGl == null ? null : interestGl.toString());
        p.put("interest_gl_code", interestGl == null ? null : in.interestGlCode().trim());
        p.put("interest_rate", rate.toPlainString());
        p.put("capitalise", capitalise);
        p.put("min_balance", amount(in.minBalance(), "min_balance").toPlainString());
        p.put("min_opening", amount(in.minOpening(), "min_opening").toPlainString());
        p.put("dormant_after_days", in.dormantAfterDays());
        p.put("term_days", line.equals("FIXED_DEPOSIT") ? term : null);
        p.put("charge_codes", charges);
        p.put("charge_ids", chargeIds);
        p.put("status", status);
        String summary = (id == null ? "New product " : "Change to product ") + code + ": " + p.get("name") + " · " + line.toLowerCase(Locale.ROOT)
                .replace('_', ' ') + " · " + currency + " · " + rate.stripTrailingZeros().toPlainString() + "% a year";
        return approvals.create(PRODUCT_KIND, summary.length() > 300 ? summary.substring(0, 300) : summary, p, maker);
    }

    @Transactional
    public String applyProduct(JsonNode p) {
        String id = text(p.get("id"));
        UUID pid = id == null ? UUID.randomUUID() : UUID.fromString(id);
        MapSqlParameterSource s = new MapSqlParameterSource().addValue("id", pid).addValue("code", p.get("code").asText())
                .addValue("name", p.get("name").asText()).addValue("line", p.get("line").asText()).addValue("currency", p.get("currency").asText())
                .addValue("bgl", UUID.fromString(p.get("balance_gl_id").asText()))
                .addValue("igl", text(p.get("interest_gl_id")) == null ? null : UUID.fromString(p.get("interest_gl_id").asText()))
                .addValue("rate", new BigDecimal(p.get("interest_rate").asText())).addValue("cap", p.get("capitalise").asText())
                .addValue("minbal", new BigDecimal(p.get("min_balance").asText())).addValue("minopen", new BigDecimal(p.get("min_opening").asText()))
                .addValue("dormant", p.get("dormant_after_days").isNull() ? null : p.get("dormant_after_days").asInt())
                .addValue("term", p.get("term_days").isNull() ? null : p.get("term_days").asInt()).addValue("status", p.get("status").asText())
                .addValue("tier", p.has("tier_method") ? p.get("tier_method").asText() : "NONE");
        if (id == null) {
            jdbc.update("""
                    INSERT INTO products (id, code, name, line, currency, balance_gl_id, interest_gl_id, interest_rate, capitalise, min_balance,
                        min_opening, dormant_after_days, term_days, status, tier_method)
                    VALUES (:id, :code, :name, :line, :currency, :bgl, :igl, :rate, :cap, :minbal, :minopen, :dormant, :term, :status, :tier)
                    """, s);
        } else {
            jdbc.update("""
                    UPDATE products SET name = :name, balance_gl_id = :bgl, interest_gl_id = :igl, interest_rate = :rate, capitalise = :cap,
                        min_balance = :minbal, min_opening = :minopen, dormant_after_days = :dormant, term_days = :term, status = :status,
                        tier_method = :tier
                    WHERE id = :id
                    """, s);
            jdbc.update("DELETE FROM product_charges WHERE product_id = :id", Map.of("id", pid));
        }
        jdbc.update("DELETE FROM product_interest_tiers WHERE product_id = :id", Map.of("id", pid));
        if (p.has("tiers")) {
            for (JsonNode t : p.get("tiers")) {
                jdbc.update("INSERT INTO product_interest_tiers (product_id, from_balance, rate) VALUES (:p, :f, :r)",
                        new MapSqlParameterSource().addValue("p", pid).addValue("f", new BigDecimal(t.get("from_balance").asText()))
                                .addValue("r", new BigDecimal(t.get("rate").asText())));
            }
        }
        jdbc.update("""
                INSERT INTO product_rate_history (product_id, effective_on, rate, tier_method, tiers)
                SELECT :p, coalesce(max(business_date), current_date), :rate, :tier, :tiers FROM business_dates WHERE status <> 'CLOSED'
                """, new MapSqlParameterSource().addValue("p", pid).addValue("rate", new BigDecimal(p.get("interest_rate").asText()))
                .addValue("tier", p.has("tier_method") ? p.get("tier_method").asText() : "NONE")
                .addValue("tiers", p.has("tiers") ? p.get("tiers").toString() : "[]"));
        for (JsonNode c : p.get("charge_ids")) {
            jdbc.update("INSERT INTO product_charges (product_id, charge_id) VALUES (:p, :c)",
                    new MapSqlParameterSource().addValue("p", pid).addValue("c", UUID.fromString(c.asText())));
        }
        audit.record(id == null ? "product.created" : "product.changed", "product", p.get("code").asText(), Map.of("definition", p));
        return p.get("code").asText();
    }

    // ---- reading -----------------------------------------------------------------------------------------------

    public List<Map<String, Object>> products() {
        return jdbc.queryForList("""
                SELECT p.id::text AS id, p.code, p.name, p.line, p.currency, p.interest_rate::text AS interest_rate, p.capitalise, p.tier_method,
                       coalesce((SELECT json_agg(json_build_object('from_balance', t.from_balance::text, 'rate', t.rate::text) ORDER BY t.from_balance)::text
                                 FROM product_interest_tiers t WHERE t.product_id = p.id), '[]') AS tiers,
                       p.min_balance::text AS min_balance, p.min_opening::text AS min_opening, p.dormant_after_days, p.term_days, p.status,
                       b.code AS balance_gl_code, b.name AS balance_gl_name, i.code AS interest_gl_code,
                       (SELECT count(*) FROM accounts a WHERE a.product_id = p.id AND a.status IN ('ACTIVE', 'DORMANT')) AS accounts,
                       coalesce((SELECT json_agg(c.code ORDER BY c.code)::text FROM product_charges pc JOIN charges c ON c.id = pc.charge_id
                                 WHERE pc.product_id = p.id), '[]') AS charge_codes
                FROM products p JOIN gl_accounts b ON b.id = p.balance_gl_id LEFT JOIN gl_accounts i ON i.id = p.interest_gl_id
                ORDER BY p.line, p.code
                """, Map.of()).stream().map(this::withJsonCharges).toList();
    }

    /** Every rate (and tier set) the product has had, newest first. */
    public List<Map<String, Object>> rateHistory(UUID product) {
        return jdbc.queryForList("""
                SELECT effective_on, rate::text AS rate, tier_method, tiers, created_at FROM product_rate_history WHERE product_id = :p ORDER BY id DESC
                """, Map.of("p", product));
    }

    public List<Map<String, Object>> charges() {
        return jdbc.queryForList("""
                SELECT c.id::text AS id, c.code, c.name, c.kind, c.event, c.flat_amount::text AS flat_amount, c.percent::text AS percent,
                       c.min_amount::text AS min_amount, c.max_amount::text AS max_amount, c.active, g.code AS income_gl_code, g.name AS income_gl_name
                FROM charges c JOIN gl_accounts g ON g.id = c.income_gl_id ORDER BY c.code
                """, Map.of());
    }

    private Map<String, Object> withJsonCharges(Map<String, Object> row) {
        Map<String, Object> out = new LinkedHashMap<>(row);
        try {
            out.put("charge_codes", json.readTree((String) row.get("charge_codes")));
            out.put("tiers", json.readTree((String) row.get("tiers")));
        } catch (JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
        return out;
    }

    // ---- checks ------------------------------------------------------------------------------------------------

    /** A postable, open GL account of the right type; for balances, one only the system posts to (customer money). */
    private UUID gl(String code, String type, String field, boolean systemOnly) {
        if (code == null || code.isBlank()) {
            throw ApiException.invalid("required", field);
        }
        List<Map<String, Object>> found = jdbc.queryForList(
                "SELECT id, type, postable, active, manual_posting FROM gl_accounts WHERE code = :c", Map.of("c", code.trim()));
        if (found.isEmpty()) {
            throw ApiException.invalid("unknown_account", field);
        }
        Map<String, Object> g = found.get(0);
        if (!Boolean.TRUE.equals(g.get("postable")) || !Boolean.TRUE.equals(g.get("active"))) {
            throw ApiException.invalid("account_not_postable", field);
        }
        if (!type.equals(g.get("type"))) {
            throw ApiException.invalid("wrong_gl_type_" + type.toLowerCase(Locale.ROOT), field);
        }
        if (systemOnly && Boolean.TRUE.equals(g.get("manual_posting"))) {
            throw ApiException.invalid("balance_gl_must_be_system_only", field);
        }
        return (UUID) g.get("id");
    }

    private static boolean interestGlCodeMissing(ProductIn in) {
        return in.interestGlCode() == null || in.interestGlCode().isBlank();
    }

    private boolean exists(String sql, String code) {
        Integer n = jdbc.queryForObject(sql, Map.of("c", code), Integer.class);
        return n != null && n > 0;
    }

    private String code(String value) {
        String c = value == null ? "" : value.trim().toUpperCase(Locale.ROOT);
        if (!c.matches("[A-Z0-9][A-Z0-9-]{1,19}")) {
            throw ApiException.invalid("invalid_code", "code");
        }
        return c;
    }

    private static String describe(Map<String, Object> c) {
        StringBuilder b = new StringBuilder();
        if (new BigDecimal((String) c.get("flat_amount")).signum() > 0) {
            b.append(c.get("flat_amount")).append(" RWF");
        }
        if (new BigDecimal((String) c.get("percent")).signum() > 0) {
            b.append(b.isEmpty() ? "" : " + ").append(c.get("percent")).append("%");
        }
        b.append(c.get("kind").equals("MONTHLY") ? ", monthly" : ", on each " + ((String) c.get("event")).toLowerCase(Locale.ROOT).replace('_', ' '));
        return b.toString();
    }

    private static BigDecimal amount(BigDecimal v, String field) {
        if (v == null) {
            return BigDecimal.ZERO.setScale(2);
        }
        if (v.signum() < 0 || v.stripTrailingZeros().scale() > 2) {
            throw ApiException.invalid("invalid_amount", field);
        }
        return v.setScale(2, RoundingMode.UNNECESSARY);
    }

    private static String required(String v, String field) {
        if (v == null || v.isBlank() || v.trim().length() > 120) {
            throw ApiException.invalid("required", field);
        }
        return v.trim();
    }

    private static String upper(String v) {
        return v == null ? "" : v.trim().toUpperCase(Locale.ROOT);
    }

    private static String text(JsonNode n) {
        return n == null || n.isNull() ? null : n.asText();
    }

    private static BigDecimal dec(JsonNode n) {
        return n == null || n.isNull() ? null : new BigDecimal(n.asText());
    }
}
