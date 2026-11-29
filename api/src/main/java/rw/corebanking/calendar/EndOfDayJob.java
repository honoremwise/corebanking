package rw.corebanking.calendar;

import java.time.LocalDate;

/**
 * One step of close of business (interest accruals, periodic charges, maturities, dormancy...). Runs, in
 * {@link #order()} order, in the same transaction that closes the day: all of them happen, or none.
 * {@code closing} is the day being closed; {@code next} the day that opens, so a job can count every calendar day in
 * between (interest accrues on holidays and weekends too).
 */
public interface EndOfDayJob {

    String name();

    default int order() {
        return 100;
    }

    /** Returns a short line for the log of the close (e.g. "1,204 accounts accrued"). */
    String run(LocalDate closing, LocalDate next);
}
