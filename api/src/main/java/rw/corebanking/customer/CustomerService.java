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

    public CustomerService(NamedParameterJdbcTemplate jdbc, ApprovalService approvals, BusinessDateService days,
                           AuditService audit, ObjectMapper json) {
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

    @Transactional
    public Opened open(CustomerIn in, StaffPrincipal maker) {
        LocalDate today = days.current().date();
        boolean individual = "INDIVIDUAL".equals(in.type());
        if (!individual && !"COMPANY".equals(in.type())) {
            throw ApiException.invalid("invalid", "type");
        }
        UUID branch = in.branchId() != null ? in.branchId() : maker.branchId();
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

        String displayName;
        String nationality = null;
        String idType = null;
        String idNumber = null;
        List<OwnerIn> owners = in.beneficialOwners() == null ? List.of() : in.beneficialOwners();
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
            idType = Kyc.idType(in.idType(), "id_type");
            idNumber = Kyc.idNumber(idType, in.idNumber(), in.dateOfBirth(), "id_number");
            if (in.idExpiry() != null && !in.idExpiry().isAfter(today)) {
                throw ApiException.invalid("id_expired", "id_expiry");
            }
            if ("PASSPORT".equals(idType) && in.idExpiry() == null) {
                throw ApiException.invalid("required", "id_expiry");
            }
            if (!owners.isEmpty()) {
                throw ApiException.invalid("owners_only_for_companies", "beneficial_owners");
            }
            displayName = (first + " " + (text(in.otherNames()) == null ? "" : in.otherNames().trim() + " ") + last).trim();
        } else {
            displayName = required(in.legalName(), "legal_name");
            required(in.registrationNumber(), "registration_number");
            if (text(in.tin()) != null && !in.tin().trim().matches("\\d{9}")) {
                throw ApiException.invalid("invalid_tin", "tin");
            }
            if (in.incorporationDate() != null && in.incorporationDate().isAfter(today)) {
                throw ApiException.invalid("invalid", "incorporation_date");
            }
            if (owners.isEmpty()) {
                throw ApiException.invalid("owners_required", "beneficial_owners");
            }
            if (owners.size() > 20) {
                throw ApiException.invalid("too_many_owners", "beneficial_owners");
            }
            BigDecimal total = BigDecimal.ZERO;
            for (int i = 0; i < owners.size(); i++) {
                OwnerIn o = owners.get(i);
                String f = "beneficial_owners." + i;
                required(o.fullName(), f + ".full_name");
                code(required(o.nationality(), f + ".nationality"), f + ".nationality");
                String t = Kyc.idType(o.idType(), f + ".id_type");
                Kyc.idNumber(t, o.idNumber(), o.dateOfBirth(), f + ".id_number");
                if (o.ownershipPercent() == null || o.ownershipPercent().signum() <= 0
                        || o.ownershipPercent().compareTo(new BigDecimal("100")) > 0 || o.ownershipPercent().scale() > 2) {
                    throw ApiException.invalid("invalid_percent", f + ".ownership_percent");
                }
                total = total.add(o.ownershipPercent());
            }
            if (total.compareTo(new BigDecimal("100")) > 0) {
                throw ApiException.invalid("ownership_over_100", "beneficial_owners");
            }
        }

        duplicateCheck(individual, idType, idNumber, in.registrationNumber());
        CustomerRisk.Rating risk = CustomerRisk.rate(in.type(), nationality, country, in.pep(), turnover,
                owners.stream().map(o -> new CustomerRisk.Owner(o.nationality().trim().toUpperCase(Locale.ROOT), o.pep())).toList());

        UUID id = UUID.randomUUID();
        Long seq = jdbc.queryForObject("SELECT nextval('customer_number_seq')", Map.of(), Long.class);
        String number = "C" + String.format("%08d", seq);
        MapSqlParameterSource p = new MapSqlParameterSource()
                .addValue("id", id).addValue("number", number).addValue("type", in.type()).addValue("name", displayName)
                .addValue("branch", branch)
                .addValue("first", individual ? in.firstName().trim() : null).addValue("last", individual ? in.lastName().trim() : null)
                .addValue("other", individual ? text(in.otherNames()) : null).addValue("dob", individual ? in.dateOfBirth() : null)
                .addValue("gender", individual ? text(in.gender()) : null).addValue("nationality", nationality)
                .addValue("idType", idType).addValue("idNumber", idNumber).addValue("idExpiry", individual ? in.idExpiry() : null)
                .addValue("occupation", individual ? text(in.occupation()) : null).addValue("employer", individual ? text(in.employer()) : null)
                .addValue("legal", individual ? null : in.legalName().trim()).addValue("trading", individual ? null : text(in.tradingName()))
                .addValue("reg", individual ? null : in.registrationNumber().trim()).addValue("tin", individual ? null : text(in.tin()))
                .addValue("inc", individual ? null : in.incorporationDate()).addValue("industry", individual ? null : text(in.industry()))
                .addValue("phone", phone).addValue("email", email).addValue("country", country)
                .addValue("province", text(in.province())).addValue("district", text(in.district())).addValue("sector", text(in.sector()))
                .addValue("cell", text(in.cell())).addValue("village", text(in.village())).addValue("street", text(in.street()))
                .addValue("funds", sourceOfFunds).addValue("turnover", turnover).addValue("pep", in.pep()).addValue("pepDetails", pepDetails)
                .addValue("risk", risk.level()).addValue("reasons", write(risk.reasons())).addValue("by", maker.id());
        try {
            jdbc.update("""
                    INSERT INTO customers (id, number, type, status, display_name, branch_id, first_name, last_name, other_names,
                        date_of_birth, gender, nationality, id_type, id_number, id_expiry, occupation, employer, legal_name,
                        trading_name, registration_number, tin, incorporation_date, industry, phone, email, country, province,
                        district, sector, cell, village, street, source_of_funds, expected_monthly_turnover, pep, pep_details,
                        risk_rating, risk_reasons, created_by)
                    VALUES (:id, :number, :type, 'PENDING', :name, :branch, :first, :last, :other, :dob, :gender, :nationality,
                        :idType, :idNumber, :idExpiry, :occupation, :employer, :legal, :trading, :reg, :tin, :inc, :industry,
                        :phone, :email, :country, :province, :district, :sector, :cell, :village, :street, :funds, :turnover,
                        :pep, :pepDetails, :risk, CAST(:reasons AS jsonb), :by)
                    """, p);
        } catch (DuplicateKeyException e) {
            throw ApiException.conflict("duplicate_customer");
        }
        for (OwnerIn o : owners) {
            String t = Kyc.idType(o.idType(), "id_type");
            jdbc.update("""
                    INSERT INTO beneficial_owners (id, customer_id, full_name, nationality, id_type, id_number, date_of_birth,
                        ownership_percent, pep)
                    VALUES (:id, :customer, :name, :nationality, :idType, :idNumber, :dob, :percent, :pep)
                    """, new MapSqlParameterSource().addValue("id", UUID.randomUUID()).addValue("customer", id)
                    .addValue("name", o.fullName().trim()).addValue("nationality", o.nationality().trim().toUpperCase(Locale.ROOT))
                    .addValue("idType", t).addValue("idNumber", Kyc.idNumber(t, o.idNumber(), o.dateOfBirth(), "id_number"))
                    .addValue("dob", o.dateOfBirth()).addValue("percent", o.ownershipPercent()).addValue("pep", o.pep()));
        }
        Map<String, Object> details = new LinkedHashMap<>();
        details.put("number", number);
        details.put("type", in.type());
        details.put("risk_rating", risk.level());
        audit.record("customer.opened", "customer", id, details);

        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("customer_id", id.toString());
        payload.put("number", number);
        payload.put("name", displayName);
        payload.put("type", in.type());
        payload.put("risk_rating", risk.level());
        payload.put("risk_reasons", risk.reasons());
        String summary = "New customer: " + displayName + " (" + number + ") · " + risk.level().toLowerCase(Locale.ROOT) + " risk";
        UUID approval = approvals.create(KIND, summary.length() > 300 ? summary.substring(0, 300) : summary, payload, maker);
        return new Opened(id, number, "PENDING", risk.level(), approval);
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
                FROM beneficial_owners WHERE customer_id = :id ORDER BY ownership_percent DESC, full_name
                """, Map.of("id", id), (rs, i) -> row(rs)));
        out.put("approval", jdbc.query("""
                SELECT id, status, checker_name, decided_at, reason FROM approvals
                WHERE kind = :kind AND payload ->> 'customer_id' = :id ORDER BY created_at DESC LIMIT 1
                """, new MapSqlParameterSource().addValue("kind", KIND).addValue("id", id.toString()), (rs, i) -> row(rs))
                .stream().findFirst().orElse(null));
        audit.record("customer.viewed", "customer", id, Map.of("number", out.get("number")));
        return out;
    }

    private void duplicateCheck(boolean individual, String idType, String idNumber, String registration) {
        List<String> same = individual
                ? jdbc.query("SELECT number FROM customers WHERE type = 'INDIVIDUAL' AND id_type = :t AND id_number = :n "
                        + "AND status IN ('PENDING', 'ACTIVE')", new MapSqlParameterSource().addValue("t", idType).addValue("n", idNumber),
                        (rs, i) -> rs.getString(1))
                : jdbc.query("SELECT number FROM customers WHERE type = 'COMPANY' AND registration_number = :r "
                        + "AND status IN ('PENDING', 'ACTIVE')", Map.of("r", registration.trim()), (rs, i) -> rs.getString(1));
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
