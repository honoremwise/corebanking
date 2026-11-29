package rw.corebanking.gl;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;

@Repository
public class GlAccounts {

    private static final String SELECT = """
            SELECT a.*, p.code AS parent_code FROM gl_accounts a LEFT JOIN gl_accounts p ON p.id = a.parent_id
            """;
    private final NamedParameterJdbcTemplate jdbc;

    public GlAccounts(NamedParameterJdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public List<GlAccount> all() {
        return jdbc.query(SELECT + " ORDER BY a.code", Map.of(), (rs, i) -> row(rs));
    }

    public Optional<GlAccount> byCode(String code) {
        return jdbc.query(SELECT + " WHERE a.code = :c", Map.of("c", code), (rs, i) -> row(rs)).stream().findFirst();
    }

    public Optional<GlAccount> byId(UUID id) {
        return jdbc.query(SELECT + " WHERE a.id = :id", Map.of("id", id), (rs, i) -> row(rs)).stream().findFirst();
    }

    public List<GlAccount> byIds(Collection<UUID> ids) {
        if (ids.isEmpty()) {
            return List.of();
        }
        return jdbc.query(SELECT + " WHERE a.id IN (:ids)", Map.of("ids", ids), (rs, i) -> row(rs));
    }

    private static GlAccount row(ResultSet rs) throws SQLException {
        return new GlAccount(rs.getObject("id", UUID.class), rs.getString("code"), rs.getString("name"), rs.getString("type"),
                rs.getString("currency"), rs.getObject("parent_id", UUID.class), rs.getString("parent_code"),
                rs.getBoolean("postable"), rs.getBoolean("manual_posting"), rs.getBoolean("active"));
    }
}
