package rw.corebanking.fx;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Component;
import rw.corebanking.common.ApiException;
import rw.corebanking.config.CoreProperties;

/**
 * Exchange rates in force on a day (the latest approved rate effective on or before it), conversion to the base
 * currency, and the position accounts of each foreign currency. One unit of a currency is worth {@code mid} RWF.
 */
@Component
public class Rates {

    public record Rate(String currency, BigDecimal buy, BigDecimal mid, BigDecimal sell, LocalDate effectiveOn) {}

    private final NamedParameterJdbcTemplate jdbc;
    private final String base;

    public Rates(NamedParameterJdbcTemplate jdbc, CoreProperties props) {
        this.jdbc = jdbc;
        this.base = props.baseCurrency();
    }

    public String base() {
        return base;
    }

    public boolean foreign(String currency) {
        return currency != null && !base.equals(currency);
    }

    /** The open (or closing) business day. */
    public LocalDate today() {
        return jdbc.queryForObject("SELECT max(business_date) FROM business_dates WHERE status <> 'CLOSED'", Map.of(), LocalDate.class);
    }

    public Rate on(String currency, LocalDate day) {
        if (!foreign(currency)) {
            return new Rate(base, BigDecimal.ONE, BigDecimal.ONE, BigDecimal.ONE, day);
        }
        List<Rate> found = jdbc.query("""
                SELECT currency, buy, mid, sell, effective_on FROM exchange_rates WHERE currency = :c AND effective_on <= :d
                ORDER BY effective_on DESC, id DESC LIMIT 1
                """, new MapSqlParameterSource().addValue("c", currency).addValue("d", day == null ? today() : day),
                (rs, i) -> new Rate(rs.getString(1).trim(), rs.getBigDecimal(2), rs.getBigDecimal(3), rs.getBigDecimal(4),
                        rs.getObject(5, LocalDate.class)));
        if (found.isEmpty()) {
            throw new ApiException(HttpStatus.CONFLICT, "no_exchange_rate", currency);
        }
        return found.get(0);
    }

    /** {@code amount} of {@code currency} in the base currency at the mid rate, to the cent. */
    public BigDecimal toBase(String currency, BigDecimal amount, LocalDate day) {
        if (!foreign(currency)) {
            return amount;
        }
        return amount.multiply(on(currency, day).mid()).setScale(2, RoundingMode.HALF_UP);
    }

    /** {@code rwf} in the currency at the mid rate, to the cent (charges set in RWF, taken from a foreign account). */
    public BigDecimal fromBase(String currency, BigDecimal rwf, LocalDate day) {
        if (rwf == null || !foreign(currency)) {
            return rwf;
        }
        return rwf.divide(on(currency, day).mid(), 2, RoundingMode.HALF_UP);
    }

    public UUID position(String currency) {
        return gl("1950-" + currency);
    }

    public UUID equivalent(String currency) {
        return gl("1951-" + currency);
    }

    private UUID gl(String code) {
        List<UUID> found = jdbc.query("SELECT id FROM gl_accounts WHERE code = :c AND active", Map.of("c", code), (rs, i) -> rs.getObject(1, UUID.class));
        if (found.isEmpty()) {
            throw new ApiException(HttpStatus.CONFLICT, "gl_missing", code);
        }
        return found.get(0);
    }
}
