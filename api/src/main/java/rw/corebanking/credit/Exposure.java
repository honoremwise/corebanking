package rw.corebanking.credit;

import java.math.BigDecimal;
import java.util.Map;
import java.util.UUID;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Component;
import rw.corebanking.common.ApiException;

/** What the bank has lent a customer: active loans' principal, and each overdraft's limit (or what is drawn, if more). */
@Component
public class Exposure {

    private final NamedParameterJdbcTemplate jdbc;

    public Exposure(NamedParameterJdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public BigDecimal of(UUID customer) {
        return jdbc.queryForObject("""
                SELECT coalesce((SELECT sum(outstanding) FROM loans WHERE customer_id = :c AND status = 'ACTIVE'), 0)
                     + coalesce((SELECT sum(greatest(overdraft_limit, -balance)) FROM accounts
                                 WHERE customer_id = :c AND (overdraft_limit > 0 OR balance < 0)), 0)
                """, Map.of("c", customer), BigDecimal.class);
    }

    public BigDecimal singleObligorLimit() {
        return jdbc.queryForObject("SELECT single_obligor_limit FROM bank_limits", Map.of(), BigDecimal.class);
    }

    /** Refuses lending {@code more} if it takes the customer past the single-obligor limit. */
    public void check(UUID customer, BigDecimal more) {
        if (more.signum() <= 0) {
            return;
        }
        BigDecimal limit = singleObligorLimit();
        if (of(customer).add(more).compareTo(limit) > 0) {
            throw ApiException.conflict("single_obligor_limit");
        }
    }
}
