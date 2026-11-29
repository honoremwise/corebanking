package rw.corebanking.customer;

import java.io.IOException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.OffsetDateTime;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.multipart.MultipartFile;
import rw.corebanking.audit.AuditService;
import rw.corebanking.common.ApiException;
import rw.corebanking.security.SecretBox;
import rw.corebanking.security.StaffPrincipal;

/**
 * A customer's KYC documents: PDF, JPEG or PNG (known by their first bytes, not by what the browser says), up to
 * 5 MB, encrypted before they are stored, never changed or removed. Every opening of a document is recorded.
 */
@Service
public class CustomerDocuments {

    static final int MAX_BYTES = 5 * 1024 * 1024;
    static final Set<String> KINDS = Set.of("NATIONAL_ID", "PASSPORT", "REFUGEE_ID", "OWNER_ID", "CERTIFICATE_OF_INCORPORATION",
            "TAX_CERTIFICATE", "PROOF_OF_ADDRESS", "OTHER");

    private final NamedParameterJdbcTemplate jdbc;
    private final SecretBox box;
    private final AuditService audit;

    public CustomerDocuments(NamedParameterJdbcTemplate jdbc, SecretBox box, AuditService audit) {
        this.jdbc = jdbc;
        this.box = box;
        this.audit = audit;
    }

    public record Document(UUID id, String kind, String description, String fileName, String contentType, int sizeBytes,
                           String sha256, String uploadedBy, OffsetDateTime uploadedAt) {}

    public record File(String fileName, String contentType, byte[] content) {}

    @Transactional
    public Document add(UUID customer, String kind, String description, MultipartFile file, StaffPrincipal by) {
        List<String> status = jdbc.query("SELECT status FROM customers WHERE id = :id", Map.of("id", customer), (rs, i) -> rs.getString(1));
        if (status.isEmpty()) {
            throw ApiException.notFound();
        }
        if (!status.get(0).equals("PENDING") && !status.get(0).equals("ACTIVE")) {
            throw ApiException.conflict("customer_not_active");
        }
        String k = kind == null ? "" : kind.trim().toUpperCase(java.util.Locale.ROOT);
        if (!KINDS.contains(k)) {
            throw ApiException.invalid("invalid_document_kind", "kind");
        }
        if (file == null || file.isEmpty()) {
            throw ApiException.invalid("file_required", "file");
        }
        if (file.getSize() > MAX_BYTES) {
            throw ApiException.invalid("file_too_large", "file");
        }
        byte[] content;
        try {
            content = file.getBytes();
        } catch (IOException e) {
            throw ApiException.invalid("file_required", "file");
        }
        String type = sniff(content);
        if (type == null) {
            throw ApiException.invalid("unsupported_file", "file");
        }
        String name = fileName(file.getOriginalFilename(), type);
        String desc = description == null || description.isBlank() ? null : description.trim();
        if (desc != null && desc.length() > 200) {
            desc = desc.substring(0, 200);
        }
        UUID id = UUID.randomUUID();
        String sha = sha256(content);
        jdbc.update("""
                INSERT INTO customer_documents (id, customer_id, kind, description, file_name, content_type, size_bytes, sha256,
                    content, uploaded_by)
                VALUES (:id, :customer, :kind, :desc, :name, :type, :size, :sha, :content, :by)
                """, new MapSqlParameterSource().addValue("id", id).addValue("customer", customer).addValue("kind", k)
                .addValue("desc", desc).addValue("name", name).addValue("type", type).addValue("size", content.length)
                .addValue("sha", sha).addValue("content", box.sealBytes(content)).addValue("by", by.id()));
        Map<String, Object> details = new LinkedHashMap<>();
        details.put("document", id.toString());
        details.put("kind", k);
        details.put("sha256", sha);
        audit.record("customer.document_added", "customer", customer, details);
        return list(customer).stream().filter(d -> d.id().equals(id)).findFirst().orElseThrow();
    }

    public List<Document> list(UUID customer) {
        return jdbc.query("""
                SELECT d.id, d.kind, d.description, d.file_name, d.content_type, d.size_bytes, d.sha256, s.full_name, d.uploaded_at
                FROM customer_documents d JOIN staff s ON s.id = d.uploaded_by WHERE d.customer_id = :id ORDER BY d.uploaded_at DESC
                """, Map.of("id", customer), (rs, i) -> new Document(rs.getObject(1, UUID.class), rs.getString(2), rs.getString(3),
                rs.getString(4), rs.getString(5), rs.getInt(6), rs.getString(7), rs.getString(8), rs.getObject(9, OffsetDateTime.class)));
    }

    /** The document itself, decrypted; checked against its SHA-256, and the look recorded. */
    public File open(UUID customer, UUID document) {
        List<File> found = jdbc.query("""
                SELECT file_name, content_type, content, sha256 FROM customer_documents WHERE id = :doc AND customer_id = :customer
                """, new MapSqlParameterSource().addValue("doc", document).addValue("customer", customer), (rs, i) -> {
                    byte[] plain = box.openBytes(rs.getBytes("content"));
                    if (!sha256(plain).equals(rs.getString("sha256"))) {
                        throw new IllegalStateException("Document " + document + " does not match its SHA-256");
                    }
                    return new File(rs.getString("file_name"), rs.getString("content_type"), plain);
                });
        if (found.isEmpty()) {
            throw ApiException.notFound();
        }
        audit.record("customer.document_viewed", "customer", customer, Map.of("document", document.toString()));
        return found.get(0);
    }

    /** What the file really is, from its first bytes: PDF, JPEG or PNG; anything else is refused. */
    static String sniff(byte[] b) {
        if (b.length >= 5 && b[0] == '%' && b[1] == 'P' && b[2] == 'D' && b[3] == 'F' && b[4] == '-') {
            return "application/pdf";
        }
        if (b.length >= 3 && (b[0] & 0xff) == 0xFF && (b[1] & 0xff) == 0xD8 && (b[2] & 0xff) == 0xFF) {
            return "image/jpeg";
        }
        byte[] png = {(byte) 0x89, 'P', 'N', 'G', 0x0D, 0x0A, 0x1A, 0x0A};
        if (b.length >= png.length && java.util.Arrays.equals(java.util.Arrays.copyOf(b, png.length), png)) {
            return "image/png";
        }
        return null;
    }

    /** A plain file name: no folders or odd characters, with the extension of what the file really is. */
    static String fileName(String given, String type) {
        String base = given == null ? "" : given.replace('\\', '/');
        base = base.substring(base.lastIndexOf('/') + 1).replaceAll("[^A-Za-z0-9 ._()-]", "_").trim();
        base = base.replaceAll("\\.[A-Za-z0-9]{1,5}$", "");
        if (base.isEmpty()) {
            base = "document";
        }
        if (base.length() > 150) {
            base = base.substring(0, 150);
        }
        return base + switch (type) {
            case "application/pdf" -> ".pdf";
            case "image/jpeg" -> ".jpg";
            default -> ".png";
        };
    }

    static String sha256(byte[] content) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(content));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
