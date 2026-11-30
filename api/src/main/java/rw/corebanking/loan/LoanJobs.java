package rw.corebanking.loan;

import java.time.LocalDate;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import rw.corebanking.calendar.EndOfDayJob;

/**
 * Close of business for loans, after the account jobs (so interest and charges are on the accounts first). For each
 * calendar day up to the next working day: instalments falling due earn their interest and fee share, then what is due
 * is collected from the loan accounts. Then days past due, classes and provisions are brought up to date.
 */
@Configuration
public class LoanJobs {

    @Bean
    public EndOfDayJob loanJob(LoanService loans) {
        return new EndOfDayJob() {
            @Override
            public String name() {
                return "Loans";
            }

            @Override
            public int order() {
                return 50;
            }

            @Override
            public String run(LocalDate closing, LocalDate next) {
                int due = 0;
                int collected = 0;
                for (LocalDate d = closing; d.isBefore(next); d = d.plusDays(1)) {
                    due += loans.recogniseDue(d, closing);
                    collected += loans.collectDue(d, closing);
                }
                int classified = loans.classify(next.minusDays(1), closing);
                int kept = loans.snapshot(closing);
                return due + " instalments due, " + collected + " collections, " + classified + " loans reclassified, " + kept + " loans kept for returns";
            }
        };
    }
}
