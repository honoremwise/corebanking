package rw.corebanking.customer;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/**
 * The customer's money-laundering risk, from what is known when they are opened, with the reasons in plain words.
 * HIGH: a politically exposed person (the customer or an owner), or a tie to a country under the FATF's call for
 * action. MEDIUM: a company, a tie to another country, or a large expected turnover. Otherwise LOW.
 * The rating sets how often KYC is reviewed: every year (HIGH), two years (MEDIUM), three years (LOW).
 */
public final class CustomerRisk {

    /** FATF "high-risk jurisdictions subject to a call for action". Check against the FATF's latest list. */
    static final Set<String> CALL_FOR_ACTION = Set.of("KP", "IR", "MM");
    static final BigDecimal LARGE_TURNOVER = new BigDecimal("50000000");  // RWF a month

    private CustomerRisk() {}

    public record Owner(String nationality, boolean pep) {}

    public record Rating(String level, List<String> reasons) {
        public LocalDate reviewDue(LocalDate from) {
            return from.plusYears(switch (level) {
                case "HIGH" -> 1;
                case "MEDIUM" -> 2;
                default -> 3;
            });
        }
    }

    /** Set.of(...).contains(null) throws: a company has no nationality. */
    private static boolean flagged(String countryCode) {
        return countryCode != null && CALL_FOR_ACTION.contains(countryCode);
    }

    public static Rating rate(String type, String nationality, String country, boolean pep, BigDecimal expectedTurnover,
                              List<Owner> owners) {
        List<String> high = new ArrayList<>();
        List<String> medium = new ArrayList<>();
        if (pep) {
            high.add("Politically exposed person");
        }
        if (owners.stream().anyMatch(Owner::pep)) {
            high.add("An owner is a politically exposed person");
        }
        boolean flagged = flagged(nationality) || flagged(country) || owners.stream().anyMatch(o -> flagged(o.nationality()));
        if (flagged) {
            high.add("Tie to a country under the FATF call for action");
        }
        if ("COMPANY".equals(type)) {
            medium.add("Company");
        }
        boolean foreign = (nationality != null && !"RW".equals(nationality)) || (country != null && !"RW".equals(country))
                || owners.stream().anyMatch(o -> !"RW".equals(o.nationality()));
        if (foreign && !flagged) {
            medium.add("Tie to another country");
        }
        if (expectedTurnover != null && expectedTurnover.compareTo(LARGE_TURNOVER) > 0) {
            medium.add("Expected turnover above 50,000,000 RWF a month");
        }
        if (!high.isEmpty()) {
            List<String> all = new ArrayList<>(high);
            all.addAll(medium);
            return new Rating("HIGH", all);
        }
        return medium.isEmpty() ? new Rating("LOW", List.of()) : new Rating("MEDIUM", medium);
    }
}
