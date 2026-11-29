package rw.corebanking.staff;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;
import rw.corebanking.calendar.BusinessDateService;
import rw.corebanking.config.CoreProperties;
import rw.corebanking.security.CurrentStaff;
import rw.corebanking.security.StaffPrincipal;

@RestController
public class MeController {

    private final CoreProperties props;
    private final BusinessDateService days;
    private final NamedParameterJdbcTemplate jdbc;

    public MeController(CoreProperties props, BusinessDateService days, NamedParameterJdbcTemplate jdbc) {
        this.props = props;
        this.days = days;
        this.jdbc = jdbc;
    }

    /** Who is signed in, for which bank, on which business date, and what waits for their approval. */
    @GetMapping("/api/me")
    public Map<String, Object> me() {
        StaffPrincipal me = CurrentStaff.get();
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("id", me.id());
        out.put("username", me.username());
        out.put("full_name", me.fullName());
        out.put("roles", me.roles());
        out.put("branch", me.branchId() == null ? null : branch(me.branchId()));
        out.put("bank_name", props.bankName());
        out.put("base_currency", props.baseCurrency());
        out.put("business_date", days.current());
        return out;
    }

    private Map<String, Object> branch(UUID id) {
        return jdbc.query("SELECT code, name FROM branches WHERE id = :id", Map.of("id", id), (rs, i) -> {
            Map<String, Object> b = new LinkedHashMap<>();
            b.put("id", id);
            b.put("code", rs.getString("code"));
            b.put("name", rs.getString("name"));
            return b;
        }).stream().findFirst().orElse(null);
    }
}
