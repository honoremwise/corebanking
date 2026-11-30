package rw.corebanking.gl;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import rw.corebanking.audit.AuditService;
import rw.corebanking.common.ApiException;

/** The chart of accounts. New accounts sit under a heading and take its type and currency. */
@RestController
@RequestMapping("/api/gl-accounts")
public class GlAccountController {

    private final GlAccounts accounts;
    private final NamedParameterJdbcTemplate jdbc;
    private final AuditService audit;

    public GlAccountController(GlAccounts accounts, NamedParameterJdbcTemplate jdbc, AuditService audit) {
        this.accounts = accounts;
        this.jdbc = jdbc;
        this.audit = audit;
    }

    public record NewAccount(@NotBlank @Pattern(regexp = "^[0-9A-Za-z.-]{1,20}$") String code,
                             @NotBlank @Size(max = 120) String name, @NotBlank String parentCode,
                             boolean postable, boolean manualPosting) {}

    public record AccountChange(@NotBlank @Size(max = 120) String name, boolean active, boolean manualPosting) {}

    @GetMapping
    public List<GlAccount> list() {
        return accounts.all();
    }

    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    @PreAuthorize("hasAuthority('gl.manage')")
    @Transactional
    public GlAccount create(@Valid @RequestBody NewAccount data) {
        GlAccount parent = accounts.byCode(data.parentCode()).orElseThrow(() -> ApiException.invalid("unknown_account", "parent_code"));
        if (parent.postable()) {
            throw ApiException.invalid("parent_is_postable", "parent_code");  // entries never sit on a heading
        }
        UUID id = UUID.randomUUID();
        try {
            jdbc.update("""
                    INSERT INTO gl_accounts (id, code, name, type, currency, parent_id, postable, manual_posting)
                    VALUES (:id, :code, :name, :type, :currency, :parent, :postable, :manual)
                    """, new MapSqlParameterSource().addValue("id", id).addValue("code", data.code()).addValue("name", data.name().trim())
                    .addValue("type", parent.type()).addValue("currency", parent.currency()).addValue("parent", parent.id())
                    .addValue("postable", data.postable()).addValue("manual", data.manualPosting()));
        } catch (DuplicateKeyException e) {
            throw new ApiException(HttpStatus.CONFLICT, "already_exists", "code");
        }
        Map<String, Object> details = new LinkedHashMap<>();
        details.put("code", data.code());
        details.put("name", data.name().trim());
        details.put("parent", parent.code());
        audit.record("gl_account.created", "gl_account", id, details);
        return accounts.byId(id).orElseThrow();
    }

    @PutMapping("/{id}")
    @PreAuthorize("hasAuthority('gl.manage')")
    @Transactional
    public GlAccount update(@PathVariable UUID id, @Valid @RequestBody AccountChange data) {
        GlAccount before = accounts.byId(id).orElseThrow(ApiException::notFound);
        jdbc.update("UPDATE gl_accounts SET name = :name, active = :active, manual_posting = :manual WHERE id = :id",
                new MapSqlParameterSource().addValue("id", id).addValue("name", data.name().trim())
                        .addValue("active", data.active()).addValue("manual", data.manualPosting()));
        Map<String, Object> details = new LinkedHashMap<>();
        details.put("code", before.code());
        details.put("name", data.name().trim());
        details.put("active", data.active());
        details.put("manual_posting", data.manualPosting());
        audit.record("gl_account.updated", "gl_account", id, details);
        return accounts.byId(id).orElseThrow();
    }
}
