package rw.corebanking;

import static org.assertj.core.api.Assertions.assertThat;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import org.junit.jupiter.api.Test;
import rw.corebanking.loan.Schedule;
import rw.corebanking.loan.Schedule.Instalment;

/** Repayment schedules against figures worked out by hand. */
class ScheduleTest {

    static final LocalDate START = LocalDate.of(2026, 1, 31);

    static BigDecimal sum(List<Instalment> s, boolean principal) {
        return s.stream().map(i -> principal ? i.principal() : i.interest()).reduce(BigDecimal.ZERO, BigDecimal::add);
    }

    @Test
    void annuityInstalmentsAreEqualAndRepayThePrincipal() {
        List<Instalment> s = Schedule.build("ANNUITY", new BigDecimal("1200000"), new BigDecimal("12"), 12, 0, START);
        assertThat(s).hasSize(12);
        assertThat(s.get(0).interest()).isEqualByComparingTo("12000.00");
        assertThat(s.get(0).total()).isEqualByComparingTo("106618.55");
        assertThat(s.get(5).total()).isEqualByComparingTo("106618.55");
        assertThat(s.get(11).total()).isEqualByComparingTo("106618.51");
        assertThat(sum(s, true)).isEqualByComparingTo("1200000");
        assertThat(sum(s, false)).isEqualByComparingTo("79422.56");
        assertThat(s.get(0).due()).isEqualTo(LocalDate.of(2026, 2, 28));   // month ends are kept
    }

    @Test
    void decliningPaysEqualPrincipalWithFallingInterest() {
        List<Instalment> s = Schedule.build("DECLINING", new BigDecimal("1200000"), new BigDecimal("12"), 12, 0, START);
        assertThat(s.get(0).principal()).isEqualByComparingTo("100000");
        assertThat(s.get(0).interest()).isEqualByComparingTo("12000");
        assertThat(s.get(11).interest()).isEqualByComparingTo("1000");
        assertThat(sum(s, false)).isEqualByComparingTo("78000");
    }

    @Test
    void flatChargesInterestOnTheOriginalAmount() {
        List<Instalment> s = Schedule.build("FLAT", new BigDecimal("1200000"), new BigDecimal("12"), 12, 0, START);
        assertThat(s).allSatisfy(i -> assertThat(i.interest()).isEqualByComparingTo("12000"));
        assertThat(sum(s, false)).isEqualByComparingTo("144000");
    }

    @Test
    void graceMonthsPayInterestOnly() {
        List<Instalment> s = Schedule.build("DECLINING", new BigDecimal("1000000"), new BigDecimal("12"), 6, 2, START);
        assertThat(s.get(0).principal()).isEqualByComparingTo("0");
        assertThat(s.get(1).interest()).isEqualByComparingTo("10000");
        assertThat(s.get(2).principal()).isEqualByComparingTo("250000");
        assertThat(sum(s, true)).isEqualByComparingTo("1000000");
    }

    @Test
    void zeroRateAnnuityJustSplitsThePrincipal() {
        List<Instalment> s = Schedule.build("ANNUITY", new BigDecimal("1000"), BigDecimal.ZERO, 3, 0, START);
        assertThat(s.get(0).principal()).isEqualByComparingTo("333.33");
        assertThat(s.get(2).principal()).isEqualByComparingTo("333.34");
        assertThat(sum(s, false)).isEqualByComparingTo("0");
    }
}
