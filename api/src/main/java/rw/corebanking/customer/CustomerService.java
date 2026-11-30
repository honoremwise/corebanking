package rw.corebanking.customer;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.math.BigDecimal;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import rw.corebanking.approval.ApprovalService;
import rw.corebanking.audit.AuditService;
import rw.corebanking.calendar.BusinessDateService;
import rw.corebanking.common.ApiException;
import rw.corebanking.common.Money;
import rw.corebanking.security.StaffPrincipal;

/**
 * Opening customers. A customer is saved as PENDING with its KYC and risk rating, and a request goes to compliance;
 * it becomes ACTIVE only when someone in compliance (not the person who opened it) approves. A rejected or
 * withdrawn request leaves the customer REJECTED, kept for the record.
 */
@Service
public class CustomerService {

    public static final String KIND = "CUSTOMER_ONBOARDING";
    static final int MIN_AGE = 18;  // minors, with a guardian, come with accounts
    private static final java.util.regex.Pattern COUNTRY = java.util.regex.Pattern.compile("[A-Z]{2}");

    private final NamedParameterJdbcTemplate jdbc;
    private final ApprovalService approvals;
    private final BusinessDateService days;
    private final AuditService audit;
    private final ObjectMapper json;
    private final rw.corebanking.aml.Watchlist watchlist;

    public CustomerService(NamedParameterJdbcTemplate jdbc, ApprovalService approvals, BusinessDateService days,
                           AuditService audit, ObjectMapper json, rw.corebanking.aml.Watchlist watchlist) {
        this.watchlist = watchlist;
        this.jdbc = jdbc;
        this.approvals = approvals;
        this.days = days;
        this.audit = audit;
        this.json = json;
    }

    public record OwnerIn(String fullName, String nationality, String idType, String idNumber, LocalDate dateOfBirth,
                          BigDecimal ownershipPercent, boolean pep) {}

    public record CustomerIn(String type, UUID branchId,
                             String firstName, String lastName, String otherNames, LocalDate dateOfBirth, String gender,
                             String nationality, String idType, String idNumber, LocalDate idExpiry, String occupation,
                             String employer,
                             String legalName, String tradingName, String registrationNumber, String tin,
                             LocalDate incorporationDate, String industry,
                             String phone, String email, String country, String province, String district, String sector,
                             String cell, String village, String street,
                             String sourceOfFunds, BigDecimal expectedMonthlyTurnover, boolean pep, String pepDetails,
                             List<OwnerIn> beneficialOwners) {}

    public record Opened(UUID id, String number, String status, String riskRating, UUID approvalId) {}

    /** A customer's details after every check: the columns to store, the owners, and the risk they give. */
    record Validated(Map<String, Object> columns, List<OwnerIn> owners, CustomerRisk.Rating risk) {
        String displayName() {
            return (String) columns.get("display_name");
        }
    }

    /** Columns a change may touch: everything but the type, the branch and the record's own bookkeeping. */
    static final List<String> EDITABLE = List.of("display_name", "first_name", "last_name", "other_names", "date_of_birth",
            "gender", "nationality", "id_type", "id_number", "id_expiry", "occupation", "employer", "legal_name", "trading_name",
            "registration_number", "tin", "incorporation_date", "industry", "phone", "email", "country", "province", "district",
            "sector", "cell", "village", "street", "source_of_funds", "expected_monthly_turnover", "pep", "pep_details",
            "risk_rating");

    /**
     * Every check on a customer's details, for opening and for changes alike. {@code self} is the customer being
     * changed (so it is not its own duplicate), or null when opening.
     */
    Validated validate(CustomerIn in, UUID fallbackBranch, UUID self) {
        LocalDate today = days.current().date();
        boolean individual = "INDIVIDUAL".equals(in.type());
        if (!individual && !"COMPANY".equals(in.type())) {
            throw ApiException.invalid("invalid", "type");
        }
        UUID branch = in.branchId() != null ? in.branchId() : fallbackBranch;
        if (branch == null) {
            throw ApiException.invalid("branch_required", "branch_id");
        }
        Integer open = jdbc.queryForObject("SELECT count(*) FROM branches WHERE id = :id AND active", Map.of("id", branch), Integer.class);
        if (open == null || open == 0) {
            throw ApiException.invalid("unknown_branch", "branch_id");
        }
        String country = code(in.country() == null || in.country().isBlank() ? "RW" : in.country(), "country");
        String phone = Kyc.phone(in.phone());
        String email = text(in.email());
        if (email != null && !email.matches("^[^@\\s]+@[^@\\s]+\\.[^@\\s]+$")) {
            throw ApiException.invalid("invalid_email", "email");
        }
        String sourceOfFunds = required(in.sourceOfFunds(), "source_of_funds");
        BigDecimal turnover = in.expectedMonthlyTurnover() == null ? null
                : Money.positive(in.expectedMonthlyTurnover(), "expected_monthly_turnover");
        String pepDetails = text(in.pepDetails());
        if (in.pep() && pepDetails == null) {
            throw ApiException.invalid("pep_details_required", "pep_details");
        }

        Map<String, Object> c = new LinkedHashMap<>();
        for (String col : EDITABLE) {
            c.put(col, null);
        }
        c.put("type", in.type());
        c.put("branch_id", branch);
        List<OwnerIn> owners = new ArrayList<>();
        String nationality = null;
        if (individual) {
            String first = required(in.firstName(), "first_name");
            String last = required(in.lastName(), "last_name");
            if (in.dateOfBirth() == null) {
                throw ApiException.invalid("required", "date_of_birth");
            }
            if (in.dateOfBirth().isAfter(today.minusYears(MIN_AGE))) {
                throw ApiException.invalid("too_young", "date_of_birth");
            }
            if (in.dateOfBirth().isBefore(today.minusYears(120))) {
                throw ApiException.invalid("invalid", "date_of_birth");
            }
            if (text(in.gender()) != null && !in.gender().trim().matches("[FM]")) {
                throw ApiException.invalid("invalid", "gender");
            }
            nationality = code(required(in.nationality(), "nationality"), "nationality");
            String idType = Kyc.idType(in.idType(), "id_type");
            String idNumber = Kyc.idNumber(idType, in.idNumber(), in.dateOfBirth(), "id_number");
            if (in.idExpiry() != null && !in.idExpiry().isAfter(today)) {
                throw ApiException.invalid("id_expired", "id_expiry");
            }
            if ("PASSPORT".equals(idType) && in.idExpiry() == null) {
                throw ApiException.invalid("required", "id_expiry");
            }
            if (in.beneficialOwners() != null && !in.beneficialOwners().isEmpty()) {
                throw ApiException.invalid("owners_only_for_companies", "beneficial_owners");
            }
            String other = text(in.otherNames());
            c.put("display_name", (first + " " + (other == null ? "" : other + " ") + last).trim());
            c.put("first_name", first);
            c.put("last_name", last);
            c.put("other_names", other);
            c.put("date_of_birth", in.dateOfBirth());
            c.put("gender", text(in.gender()));
            c.put("nationality", nationality);
            c.put("id_type", idType);
            c.put("id_number", idNumber);
            c.put("id_expiry", in.idExpiry());
            c.put("occupation", text(in.occupation()));
            c.put("employer", text(in.employer()));
            duplicateCheck(true, idType, idNumber, null, self);
        } else {
            String legal = required(in.legalName(), "legal_name");
            String registration = required(in.registrationNumber(), "registration_number");
            if (text(in.tin()) != null && !in.tin().trim().matches("\\d{9}")) {
                throw ApiException.invalid("invalid_tin", "tin");
            }
            if (in.incorporationDate() != null && in.incorporationDate().isAfter(today)) {
                throw ApiException.invalid("invalid", "incorporation_date");
            }
            List<OwnerIn> given = in.beneficialOwners() == null ? List.of() : in.beneficialOwners();
            if (given.isEmpty()) {
                throw ApiException.invalid("owners_required", "beneficial_owners");
            }
            if (given.size() > 20) {
                throw ApiException.invalid("too_many_owners", "beneficial_owners");
            }
            BigDecimal total = BigDecimal.ZERO;
            for (int i = 0; i < given.size(); i++) {
                OwnerIn o = given.get(i);
                String f = "beneficial_owners." + i;
                String name = required(o.fullName(), f + ".full_name");
                String nat = code(required(o.nationality(), f + ".nationality"), f + ".nationality");
                String t = Kyc.idType(o.idType(), f + ".id_type");
                String number = Kyc.idNumber(t, o.idNumber(), o.dateOfBirth(), f + ".id_number");
                if (o.ownershipPercent() == null || o.ownershipPercent().signum() <= 0
                        || o.ownershipPercent().compareTo(new BigDecimal("100")) > 0 || o.ownershipPercent().stripTrailingZeros().scale() > 2) {
                    throw ApiException.invalid("invalid_percent", f + ".ownership_percent");
                }
                total = total.add(o.ownershipPercent());
                owners.add(new OwnerIn(name, nat, t, number, o.dateOfBirth(), o.ownershipPercent().setScale(2, java.math.RoundingMode.UNNECESSARY), o.pep()));
            }
            if (total.compareTo(new BigDecimal("100")) > 0) {
                throw ApiException.invalid("ownership_over_100", "beneficial_owners");
            }
            c.put("display_name", legal);
            c.put("legal_name", legal);
            c.put("trading_name", text(in.tradingName()));
            c.put("registration_number", registration);
            c.put("tin", text(in.tin()));
            c.put("incorporation_date", in.incorporationDate());
            c.put("industry", text(in.industry()));
            duplicateCheck(false, null, null, registration, self);
        }
        c.put("phone", phone);
        c.put("email", email);
        c.put("country", country);
        c.put("province", text(in.province()));
        c.put("district", text(in.district()));
        c.put("sector", text(in.sector()));
        c.put("cell", text(in.cell()));
        c.put("village", text(in.village()));
        c.put("street", text(in.street()));
        c.put("source_of_funds", sourceOfFunds);
        c.put("expected_monthly_turnover", turnover);
        c.put("pep", in.pep());
        c.put("pep_details", in.pep() ? pepDetails : null);
        CustomerRisk.Rating risk = CustomerRisk.rate(in.type(), nationality, country, in.pep(), turnover,
                owners.stream().map(o -> new CustomerRisk.Owner(o.nationality(), o.pep())).toList());
        c.put("risk_rating", risk.level());
        return new Validated(c, owners, risk);
    }

    @Transactional
    public Opened open(CustomerIn in, StaffPrincipal maker) {
        Validated v = validate(in, maker.branchId(), null);
        UUID id = UUID.randomUUID();
        Long seq = jdbc.queryForObject("SELECT nextval('customer_number_seq')", Map.of(), Long.class);
        String number = "C" + String.format("%08d", seq);
        MapSqlParameterSource p = new MapSqlParameterSource().addValue("id", id).addValue("number", number)
                .addValue("reasons", write(v.risk().reasons())).addValue("by", maker.id());
        StringBuilder cols = new StringBuilder("id, number, status, risk_reasons, created_by");
        StringBuilder vals = new StringBuilder(":id, :number, 'PENDING', CAST(:reasons AS jsonb), :by");
        for (Map.Entry<String, Object> e : v.columns().entrySet()) {
            cols.append(", ").append(e.getKey());
            vals.append(", :").append(e.getKey());
            p.addValue(e.getKey(), e.getValue());
        }
        try {
            jdbc.update("INSERT INTO customers (" + cols + ") VALUES (" + vals + ")", p);
        } catch (DuplicateKeyException e) {
            throw ApiException.conflict("duplicate_customer");
        }
        insertOwners(id, v.owners());
        Map<String, Object> details = new LinkedHashMap<>();
        details.put("number", number);
        details.put("type", in.type());
        details.put("risk_rating", v.risk().level());
        audit.record("customer.opened", "customer", id, details);

        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("customer_id", id.toString());
        payload.put("number", number);
        payload.put("name", v.displayName());
        payload.put("type", in.type());
        payload.put("risk_rating", v.risk().level());
        payload.put("risk_reasons", v.risk().reasons());
        // Screened before anyone approves: a match is on the request and raises an AML alert.
        List<Map<String, Object>> matches = watchlist.screen(id);
        payload.put("watchlist_matches", matches);
        String summary = (matches.isEmpty() ? "" : "WATCH LIST MATCH · ") + "New customer: " + v.displayName() + " (" + number + ") · "
                + v.risk().level().toLowerCase(Locale.ROOT) + " risk";
        UUID approval = approvals.create(KIND, cut(summary), payload, maker);
        return new Opened(id, number, "PENDING", v.risk().level(), approval);
    }

    public static final String CHANGE_KIND = "CUSTOMER_CHANGE";

    public record Change(String field, String before, String after) {}

    /**
     * A change to an active customer's details, applied when compliance approves (as a new customer is). The request
     * carries the new details in full and what changes, field by field. One change waits at a time.
     */
    @Transactional
    public UUID requestChange(UUID id, String reason, CustomerIn in, StaffPrincipal maker) {
        Map<String, Object> current = currentRow(id);
        if (!"ACTIVE".equals(current.get("status"))) {
            throw ApiException.conflict("customer_not_active");
        }
        if (!current.get("type").equals(in.type())) {
            throw ApiException.invalid("type_cannot_change", "type");
        }
        Integer waiting = jdbc.queryForObject("""
                SELECT count(*) FROM approvals WHERE kind = :kind AND status = 'PENDING' AND payload ->> 'customer_id' = :id
                """, new MapSqlParameterSource().addValue("kind", CHANGE_KIND).addValue("id", id.toString()), Integer.class);
        if (waiting != null && waiting > 0) {
            throw ApiException.conflict("change_waiting");
        }
        String why = required(reason, "reason");
        CustomerIn sameBranch = withBranch(in, (UUID) current.get("branch_id"));
        Validated v = validate(sameBranch, null, id);
        List<Change> changes = diff(current, v, owners(id));
        if (changes.isEmpty()) {
            throw ApiException.invalid("nothing_changed", null);
        }
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("customer_id", id.toString());
        payload.put("number", current.get("number"));
        payload.put("name", current.get("display_name"));
        payload.put("reason", why.length() > 300 ? why.substring(0, 300) : why);
        payload.put("changes", changes);
        payload.put("risk_before", current.get("risk_rating"));
        payload.put("risk_after", v.risk().level());
        payload.put("details", sameBranch);
        String summary = "Change to " + current.get("display_name") + " (" + current.get("number") + "): "
                + String.join(", ", changes.stream().map(Change::field).toList());
        UUID approval = approvals.create(CHANGE_KIND, cut(summary), payload, maker);
        audit.record("customer.change_requested", "customer", id, Map.of("fields", changes.stream().map(Change::field).toList()));
        return approval;
    }

    /** Compliance approved a change: checked again (things may have moved on), then applied. */
    @Transactional
    public String applyChange(JsonNode payload) {
        UUID id = UUID.fromString(payload.get("customer_id").asText());
        Map<String, Object> current = currentRowForUpdate(id);
        if (!"ACTIVE".equals(current.get("status"))) {
            throw ApiException.conflict("customer_not_active");
        }
        CustomerIn in;
        try {
            in = json.treeToValue(payload.get("details"), CustomerIn.class);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
        Validated v = validate(withBranch(in, (UUID) current.get("branch_id")), null, id);
        List<Change> changes = diff(current, v, owners(id));
        MapSqlParameterSource p = new MapSqlParameterSource().addValue("id", id).addValue("reasons", write(v.risk().reasons()));
        StringBuilder set = new StringBuilder("risk_reasons = CAST(:reasons AS jsonb)");
        for (String col : EDITABLE) {
            set.append(", ").append(col).append(" = :").append(col);
            p.addValue(col, v.columns().get(col));
        }
        // A higher risk brings the KYC review forward; a lower one keeps the date already set.
        LocalDate due = v.risk().reviewDue(days.current().date());
        LocalDate currentDue = (LocalDate) current.get("kyc_review_due");
        p.addValue("due", currentDue == null || due.isBefore(currentDue) ? due : currentDue);
        set.append(", kyc_review_due = :due");
        try {
            jdbc.update("UPDATE customers SET " + set + " WHERE id = :id", p);
        } catch (DuplicateKeyException e) {
            throw ApiException.conflict("duplicate_customer");
        }
        if (changes.stream().anyMatch(c -> c.field().equals("beneficial_owners"))) {
            jdbc.update("UPDATE beneficial_owners SET removed_at = now() WHERE customer_id = :id AND removed_at IS NULL", Map.of("id", id));
            insertOwners(id, v.owners());
        }
        Map<String, Object> details = new LinkedHashMap<>();
        details.put("changes", changes);
        details.put("risk_rating", v.risk().level());
        audit.record("customer.changed", "customer", id, details);
        watchlist.screen(id);
        return (String) current.get("number");
    }

    private void insertOwners(UUID customer, List<OwnerIn> owners) {
        for (OwnerIn o : owners) {
            jdbc.update("""
                    INSERT INTO beneficial_owners (id, customer_id, full_name, nationality, id_type, id_number, date_of_birth,
                        ownership_percent, pep)
                    VALUES (:id, :customer, :name, :nationality, :idType, :idNumber, :dob, :percent, :pep)
                    """, new MapSqlParameterSource().addValue("id", UUID.randomUUID()).addValue("customer", customer)
                    .addValue("name", o.fullName()).addValue("nationality", o.nationality()).addValue("idType", o.idType())
                    .addValue("idNumber", o.idNumber()).addValue("dob", o.dateOfBirth()).addValue("percent", o.ownershipPercent())
                    .addValue("pep", o.pep()));
        }
    }

    private List<OwnerIn> owners(UUID customer) {
        return jdbc.query("""
                SELECT full_name, nationality, id_type, id_number, date_of_birth, ownership_percent, pep FROM beneficial_owners
                WHERE customer_id = :id AND removed_at IS NULL ORDER BY ownership_percent DESC, full_name
                """, Map.of("id", customer), (rs, i) -> new OwnerIn(rs.getString(1), rs.getString(2), rs.getString(3),
                rs.getString(4), rs.getObject(5, LocalDate.class), rs.getBigDecimal(6), rs.getBoolean(7)));
    }

    /** What a change would do, field by field, in words a person checks (owners as one line). */
    static List<Change> diff(Map<String, Object> current, Validated v, List<OwnerIn> currentOwners) {
        List<Change> out = new ArrayList<>();
        for (String col : EDITABLE) {
            String before = shown(current.get(col));
            String after = shown(v.columns().get(col));
            if (!java.util.Objects.equals(before, after)) {
                out.add(new Change(col, before, after));
            }
        }
        if ("COMPANY".equals(current.get("type"))) {
            String before = ownersText(currentOwners);
            String after = ownersText(v.owners());
            if (!before.equals(after)) {
                out.add(new Change("beneficial_owners", before, after));
            }
        }
        return out;
    }

    private static String ownersText(List<OwnerIn> owners) {
        return String.join("; ", owners.stream()
                .sorted(java.util.Comparator.comparing(OwnerIn::ownershipPercent).reversed().thenComparing(OwnerIn::fullName))
                .map(o -> o.fullName() + " (" + o.nationality() + ", " + o.idType() + " " + o.idNumber() + ", "
                        + o.ownershipPercent().stripTrailingZeros().toPlainString() + "%" + (o.pep() ? ", PEP" : "") + ")")
                .toList());
    }

    private static String shown(Object v) {
        if (v == null) {
            return null;
        }
        if (v instanceof BigDecimal b) {
            return b.stripTrailingZeros().toPlainString();
        }
        String s = v.toString();
        return s.isEmpty() ? null : s;
    }

    private static CustomerIn withBranch(CustomerIn in, UUID branch) {
        return new CustomerIn(in.type(), branch, in.firstName(), in.lastName(), in.otherNames(), in.dateOfBirth(), in.gender(),
                in.nationality(), in.idType(), in.idNumber(), in.idExpiry(), in.occupation(), in.employer(), in.legalName(),
                in.tradingName(), in.registrationNumber(), in.tin(), in.incorporationDate(), in.industry(), in.phone(), in.email(),
                in.country(), in.province(), in.district(), in.sector(), in.cell(), in.village(), in.street(), in.sourceOfFunds(),
                in.expectedMonthlyTurnover(), in.pep(), in.pepDetails(), in.beneficialOwners());
    }

    private Map<String, Object> currentRow(UUID id) {
        List<Map<String, Object>> rows = jdbc.query("SELECT * FROM customers WHERE id = :id", Map.of("id", id), (rs, i) -> row(rs));
        if (rows.isEmpty()) {
            throw ApiException.notFound();
        }
        return rows.get(0);
    }

    private Map<String, Object> currentRowForUpdate(UUID id) {
        List<Map<String, Object>> rows = jdbc.query("SELECT * FROM customers WHERE id = :id FOR UPDATE", Map.of("id", id), (rs, i) -> row(rs));
        if (rows.isEmpty()) {
            throw ApiException.notFound();
        }
        return rows.get(0);
    }

    private static String cut(String summary) {
        return summary.length() > 300 ? summary.substring(0, 300) : summary;
    }

    /** Compliance approved: the customer becomes ACTIVE, with the date their KYC is next reviewed. */
    @Transactional
    public String approve(UUID id, StaffPrincipal checker) {
        List<String> found = jdbc.query("SELECT risk_rating FROM customers WHERE id = :id AND status = 'PENDING' FOR UPDATE",
                Map.of("id", id), (rs, i) -> rs.getString(1));
        if (found.isEmpty()) {
            throw ApiException.conflict("customer_not_pending");
        }
        LocalDate today = days.current().date();
        LocalDate due = new CustomerRisk.Rating(found.get(0), List.of()).reviewDue(today);
        jdbc.update("""
                UPDATE customers SET status = 'ACTIVE', approved_at = now(), approved_by = :by, kyc_review_due = :due WHERE id = :id
                """, new MapSqlParameterSource().addValue("id", id).addValue("by", checker.id()).addValue("due", due));
        String number = jdbc.queryForObject("SELECT number FROM customers WHERE id = :id", Map.of("id", id), String.class);
        audit.record("customer.approved", "customer", id, Map.of("number", number, "kyc_review_due", due.toString()));
        return number;
    }

    @Transactional
    public void rejected(UUID id, String reason, boolean withdrawn) {
        jdbc.update("UPDATE customers SET status = 'REJECTED', rejection_reason = :reason WHERE id = :id AND status = 'PENDING'",
                new MapSqlParameterSource().addValue("id", id)
                        .addValue("reason", withdrawn ? "Withdrawn by the person who opened it" : reason));
        audit.record(withdrawn ? "customer.withdrawn" : "customer.rejected", "customer", id, Map.of());
    }

    public record Row(UUID id, String number, String type, String status, String displayName, String idNumber,
                      String registrationNumber, String phone, String riskRating, boolean pep, LocalDate kycReviewDue,
                      String branchCode, java.time.OffsetDateTime createdAt) {}

    public List<Row> search(String q, String status, int page, int size) {
        String like = q == null || q.isBlank() ? null : "%" + q.trim().toLowerCase(Locale.ROOT).replace("%", "\\%").replace("_", "\\_") + "%";
        String digits = q == null ? "" : q.replaceAll("\\D", "");
        return jdbc.query("""
                SELECT c.id, c.number, c.type, c.status, c.display_name, c.id_number, c.registration_number, c.phone,
                       c.risk_rating, c.pep, c.kyc_review_due, b.code AS branch_code, c.created_at
                FROM customers c JOIN branches b ON b.id = c.branch_id
                WHERE (CAST(:status AS text) IS NULL OR c.status = :status)
                  AND (CAST(:like AS text) IS NULL OR lower(c.display_name) LIKE :like OR lower(c.number) LIKE :like
                       OR lower(c.id_number) LIKE :like OR lower(c.registration_number) LIKE :like OR c.tin LIKE :like
                       OR (length(:digits) >= 6 AND regexp_replace(coalesce(c.phone, ''), '\\D', '', 'g') LIKE '%' || :digits || '%'))
                ORDER BY c.created_at DESC LIMIT :limit OFFSET :offset
                """, new MapSqlParameterSource().addValue("status", status).addValue("like", like).addValue("digits", digits)
                .addValue("limit", size + 1).addValue("offset", (page - 1) * size), (rs, i) -> new Row(
                rs.getObject("id", UUID.class), rs.getString("number"), rs.getString("type"), rs.getString("status"),
                rs.getString("display_name"), rs.getString("id_number"), rs.getString("registration_number"),
                rs.getString("phone"), rs.getString("risk_rating"), rs.getBoolean("pep"),
                rs.getObject("kyc_review_due", LocalDate.class), rs.getString("branch_code"),
                rs.getObject("created_at", java.time.OffsetDateTime.class)));
    }

    /** Everything on file about one customer. Every look is recorded (personal data). */
    public Map<String, Object> get(UUID id) {
        List<Map<String, Object>> found = jdbc.query("""
                SELECT c.*, b.code AS branch_code, b.name AS branch_name, m.full_name AS created_by_name,
                       a.full_name AS approved_by_name
                FROM customers c JOIN branches b ON b.id = c.branch_id JOIN staff m ON m.id = c.created_by
                LEFT JOIN staff a ON a.id = c.approved_by WHERE c.id = :id
                """, Map.of("id", id), (rs, i) -> row(rs));
        if (found.isEmpty()) {
            throw ApiException.notFound();
        }
        Map<String, Object> out = found.get(0);
        out.put("beneficial_owners", jdbc.query("""
                SELECT full_name, nationality, id_type, id_number, date_of_birth, ownership_percent, pep
                FROM beneficial_owners WHERE customer_id = :id AND removed_at IS NULL ORDER BY ownership_percent DESC, full_name
                """, Map.of("id", id), (rs, i) -> row(rs)));
        out.put("pending_change", jdbc.query("""
                SELECT id, maker_name, created_at, payload -> 'changes' AS changes, payload ->> 'reason' AS reason FROM approvals
                WHERE kind = :kind AND status = 'PENDING' AND payload ->> 'customer_id' = :id
                """, new MapSqlParameterSource().addValue("kind", CHANGE_KIND).addValue("id", id.toString()), (rs, i) -> row(rs))
                .stream().findFirst().orElse(null));
        out.put("approval", jdbc.query("""
                SELECT id, status, checker_name, decided_at, reason FROM approvals
                WHERE kind = :kind AND payload ->> 'customer_id' = :id ORDER BY created_at DESC LIMIT 1
                """, new MapSqlParameterSource().addValue("kind", KIND).addValue("id", id.toString()), (rs, i) -> row(rs))
                .stream().findFirst().orElse(null));
        audit.record("customer.viewed", "customer", id, Map.of("number", out.get("number")));
        return out;
    }

    private void duplicateCheck(boolean individual, String idType, String idNumber, String registration, UUID self) {
        MapSqlParameterSource p = new MapSqlParameterSource().addValue("t", idType).addValue("n", idNumber)
                .addValue("r", registration).addValue("self", self);
        List<String> same = jdbc.query(individual
                ? "SELECT number FROM customers WHERE type = 'INDIVIDUAL' AND id_type = :t AND id_number = :n "
                        + "AND status IN ('PENDING', 'ACTIVE') AND (CAST(:self AS uuid) IS NULL OR id <> :self)"
                : "SELECT number FROM customers WHERE type = 'COMPANY' AND registration_number = :r "
                        + "AND status IN ('PENDING', 'ACTIVE') AND (CAST(:self AS uuid) IS NULL OR id <> :self)",
                p, (rs, i) -> rs.getString(1));
        if (!same.isEmpty()) {
            throw new ApiException(org.springframework.http.HttpStatus.CONFLICT, "duplicate_customer", same.get(0));
        }
    }

    /** A row as a map with JSON-friendly values (dates as dates, jsonb as JSON). */
    private Map<String, Object> row(ResultSet rs) throws SQLException {
        ResultSetMetaData meta = rs.getMetaData();
        Map<String, Object> out = new LinkedHashMap<>();
        for (int c = 1; c <= meta.getColumnCount(); c++) {
            Object v = rs.getObject(c);
            if ("jsonb".equals(meta.getColumnTypeName(c)) || "json".equals(meta.getColumnTypeName(c))) {
                v = read(rs.getString(c));
            } else if (v instanceof Timestamp t) {
                v = t.toInstant().atOffset(ZoneOffset.UTC);
            } else if (v instanceof java.sql.Date d) {
                v = d.toLocalDate();
            }
            out.put(meta.getColumnLabel(c), v);
        }
        return out;
    }

    private JsonNode read(String text) {
        try {
            return text == null ? null : json.readTree(text);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
    }

    private String write(Object value) {
        try {
            return json.writeValueAsString(value);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
    }

    private static String text(String value) {
        return value == null || value.isBlank() ? null : value.trim();
    }

    private static String required(String value, String field) {
        String t = text(value);
        if (t == null) {
            throw ApiException.invalid("required", field);
        }
        return t;
    }

    private static String code(String value, String field) {
        String c = value.trim().toUpperCase(Locale.ROOT);
        if (!COUNTRY.matcher(c).matches()) {
            throw ApiException.invalid("invalid_country", field);
        }
        return c;
    }
}
