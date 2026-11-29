package rw.corebanking.common;

import java.math.BigDecimal;
import java.math.RoundingMode;

/** Amounts are exact decimals with at most two decimal places; never floating point. */
public final class Money {

    public static final BigDecimal MAX = new BigDecimal("999999999999999.99");

    private Money() {}

    /** A positive amount with at most two decimals, or an "invalid_amount" refusal for the given field. */
    public static BigDecimal positive(BigDecimal amount, String field) {
        if (amount == null || amount.signum() <= 0 || amount.compareTo(MAX) > 0 || amount.stripTrailingZeros().scale() > 2) {
            throw ApiException.invalid("invalid_amount", field);
        }
        return amount.setScale(2, RoundingMode.UNNECESSARY);
    }

    public static BigDecimal zeroIfNull(BigDecimal amount) {
        return amount == null ? BigDecimal.ZERO : amount;
    }

    public static String text(BigDecimal amount) {
        return amount.setScale(2, RoundingMode.UNNECESSARY).toPlainString();
    }
}
