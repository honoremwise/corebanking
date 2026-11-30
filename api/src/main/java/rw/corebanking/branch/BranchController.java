package rw.corebanking.branch;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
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

@RestController
@RequestMapping("/api/branches")
public class BranchController {

    private final NamedParameterJdbcTemplate jdbc;
    private final AuditService audit;

    public BranchController(NamedParameterJdbcTemplate jdbc, AuditService audit) {
        this.jdbc = jdbc;
        this.audit = audit;
    }

    public record Branch(UUID id, String code, String name, boolean active) {}

    public record BranchIn(@NotBlank @Pattern(regexp = "^[A-Za-z0-9]{2,10}$") String code,
                           @NotBlank @Size(max = 120) String name, boolean active) {}

    @GetMapping
    public List<Branch> list() {
        return jdbc.query("SELECT id, code, name, active FROM branches ORDER BY code", Map.of(),
                (rs, i) -> new Branch(rs.getObject("id", UUID.class), rs.getString("code"), rs.getString("name"), rs.getBoolean("active")));
    }

    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    @PreAuthorize("hasAuthority('branch.manage')")
    @Transactional
    public Branch create(@Valid @RequestBody BranchIn data) {
        UUID id = UUID.randomUUID();
        try {
            jdbc.update("INSERT INTO branches (id, code, name, active) VALUES (:id, :code, :name, true)",
                    new MapSqlParameterSource().addValue("id", id).addValue("code", data.code().toUpperCase()).addValue("name", data.name().trim()));
        } catch (DuplicateKeyException e) {
            throw new ApiException(HttpStatus.CONFLICT, "already_exists", "code");
        }
        audit.record("branch.created", "branch", id, Map.of("code", data.code().toUpperCase(), "name", data.name().trim()));
        return new Branch(id, data.code().toUpperCase(), data.name().trim(), true);
    }

    @PutMapping("/{id}")
    @PreAuthorize("hasAuthority('branch.manage')")
    @Transactional
    public Branch update(@PathVariable UUID id, @Valid @RequestBody BranchIn data) {
        int changed = jdbc.update("UPDATE branches SET name = :name, active = :active WHERE id = :id",
                new MapSqlParameterSource().addValue("id", id).addValue("name", data.name().trim()).addValue("active", data.active()));
        if (changed == 0) {
            throw ApiException.notFound();
        }
        audit.record("branch.updated", "branch", id, Map.of("name", data.name().trim(), "active", data.active()));
        return list().stream().filter(b -> b.id().equals(id)).findFirst().orElseThrow();
    }
}
