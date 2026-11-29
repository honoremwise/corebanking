package rw.corebanking.customer;

import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import rw.corebanking.security.CurrentStaff;

/** Customers: open (approved by compliance), find, and read a customer's record. */
@RestController
@RequestMapping("/api/customers")
public class CustomerController {

    static final String READERS = "hasAnyRole('CUSTOMER_SERVICE', 'COMPLIANCE', 'BRANCH_MANAGER', 'TELLER', 'HEAD_TELLER', "
            + "'CREDIT_OFFICER', 'CREDIT_MANAGER', 'AUDITOR')";
    private static final int PAGE = 50;

    private final CustomerService customers;
    private final CustomerDocuments documents;

    public CustomerController(CustomerService customers, CustomerDocuments documents) {
        this.customers = customers;
        this.documents = documents;
    }

    @GetMapping
    @PreAuthorize(READERS)
    public Map<String, Object> search(@RequestParam(required = false) String q, @RequestParam(required = false) String status,
                                      @RequestParam(defaultValue = "1") int page) {
        int p = Math.max(page, 1);
        String s = status == null || status.isBlank() ? null : status.trim().toUpperCase(Locale.ROOT);
        List<CustomerService.Row> rows = customers.search(q, s, p, PAGE);
        boolean more = rows.size() > PAGE;
        return Map.of("items", more ? rows.subList(0, PAGE) : rows, "page", p, "more", more);
    }

    @GetMapping("/{id}")
    @PreAuthorize(READERS)
    public Map<String, Object> get(@PathVariable UUID id) {
        Map<String, Object> out = customers.get(id);
        out.put("documents", documents.list(id));
        return out;
    }

    /** A KYC document: PDF, JPEG or PNG, up to 5 MB. */
    @PostMapping(path = "/{id}/documents", consumes = org.springframework.http.MediaType.MULTIPART_FORM_DATA_VALUE)
    @ResponseStatus(HttpStatus.CREATED)
    @PreAuthorize("hasAnyRole('CUSTOMER_SERVICE', 'BRANCH_MANAGER', 'COMPLIANCE')")
    public CustomerDocuments.Document addDocument(@PathVariable UUID id, @RequestParam String kind,
                                                  @RequestParam(required = false) String description,
                                                  @RequestParam("file") org.springframework.web.multipart.MultipartFile file) {
        return documents.add(id, kind, description, file, CurrentStaff.get());
    }

    /**
     * The document. Images open in the browser, under a sandbox that runs nothing; PDFs are downloaded. Never cached:
     * they are personal data.
     */
    @GetMapping("/{id}/documents/{document}")
    @PreAuthorize(READERS)
    public org.springframework.http.ResponseEntity<byte[]> document(@PathVariable UUID id, @PathVariable UUID document) {
        CustomerDocuments.File f = documents.open(id, document);
        boolean image = f.contentType().startsWith("image/");
        org.springframework.http.ContentDisposition disposition = (image
                ? org.springframework.http.ContentDisposition.inline() : org.springframework.http.ContentDisposition.attachment())
                .filename(f.fileName(), java.nio.charset.StandardCharsets.UTF_8).build();
        return org.springframework.http.ResponseEntity.ok()
                .contentType(org.springframework.http.MediaType.parseMediaType(f.contentType()))
                .header(org.springframework.http.HttpHeaders.CONTENT_DISPOSITION, disposition.toString())
                .header("Content-Security-Policy", "sandbox; default-src 'none'; img-src 'self'")
                .header("X-Content-Type-Options", "nosniff")
                .cacheControl(org.springframework.http.CacheControl.noStore())
                .body(f.content());
    }

    public record ChangeIn(String reason, CustomerService.CustomerIn customer) {}

    /** A change to an active customer: applied when compliance approves (Approvals). */
    @PostMapping("/{id}/changes")
    @ResponseStatus(HttpStatus.CREATED)
    @PreAuthorize("hasAnyRole('CUSTOMER_SERVICE', 'BRANCH_MANAGER', 'COMPLIANCE')")
    public Map<String, Object> change(@PathVariable UUID id, @RequestBody ChangeIn data) {
        if (data.customer() == null) {
            throw rw.corebanking.common.ApiException.invalid("required", "customer");
        }
        return Map.of("approval_id", customers.requestChange(id, data.reason(), data.customer(), CurrentStaff.get()));
    }

    /** Saved as PENDING; compliance approves it (Approvals). */
    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    @PreAuthorize("hasAnyRole('CUSTOMER_SERVICE', 'BRANCH_MANAGER', 'COMPLIANCE')")
    public CustomerService.Opened open(@RequestBody CustomerService.CustomerIn data) {
        return customers.open(data, CurrentStaff.get());
    }
}
