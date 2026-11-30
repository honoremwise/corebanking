package rw.corebanking.loan;

import java.math.BigDecimal;
import java.math.MathContext;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;

/**
 * Monthly repayment schedules. The first {@code grace} instalments pay interest only; the principal is repaid over the
 * rest. ANNUITY: equal instalments (interest on the balance, the rest principal). DECLINING: equal principal, interest
 * on the balance (instalments fall). FLAT: equal principal, interest on the original amount each month. Amounts in
 * whole cents; the last instalment takes what rounding left over.
 */
public final class Schedule {

    private Schedule() {}

    public record Instalment(int n, LocalDate due, BigDecimal principal, BigDecimal interest) {
        public BigDecimal total() {
            return principal.add(interest);
        }
    }

    public static List<Instalment> build(String method, BigDecimal principal, BigDecimal annualRate, int term, int grace, LocalDate start) {
        if (grace >= term) {
            throw new IllegalArgumentException("grace must be shorter than the term");
        }
        BigDecimal r = annualRate.divide(new BigDecimal("1200"), 16, RoundingMode.HALF_UP);
        int repaying = term - grace;
        List<Instalment> out = new ArrayList<>();
        BigDecimal balance = principal;
        BigDecimal annuity = null;
        if ("ANNUITY".equals(method)) {
            annuity = r.signum() == 0 ? principal.divide(BigDecimal.valueOf(repaying), 2, RoundingMode.HALF_UP)
                    : principal.multiply(r).divide(BigDecimal.ONE.subtract(BigDecimal.ONE.add(r).pow(-repaying, MathContext.DECIMAL64)),
                    2, RoundingMode.HALF_UP);
        }
        BigDecimal equalPrincipal = principal.divide(BigDecimal.valueOf(repaying), 2, RoundingMode.HALF_UP);
        BigDecimal flatInterest = principal.multiply(r).setScale(2, RoundingMode.HALF_UP);
        for (int n = 1; n <= term; n++) {
            LocalDate due = start.plusMonths(n);
            BigDecimal interest = "FLAT".equals(method) ? flatInterest : balance.multiply(r).setScale(2, RoundingMode.HALF_UP);
            BigDecimal p;
            if (n <= grace) {
                p = BigDecimal.ZERO.setScale(2);
            } else if (n == term) {
                p = balance;
            } else if ("ANNUITY".equals(method)) {
                p = annuity.subtract(interest).max(BigDecimal.ZERO).min(balance);
            } else {
                p = equalPrincipal.min(balance);
            }
            out.add(new Instalment(n, due, p.setScale(2, RoundingMode.HALF_UP), interest));
            balance = balance.subtract(p);
        }
        return out;
    }
}
