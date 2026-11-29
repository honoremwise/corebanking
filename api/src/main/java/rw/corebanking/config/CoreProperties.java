package rw.corebanking.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

/** The installation's settings (application.yml, filled from the environment). */
@ConfigurationProperties(prefix = "corebanking")
public record CoreProperties(
        String secretKey,
        String bankName,
        String timeZone,
        String baseCurrency,
        boolean secureCookies,
        boolean allowOwnerLogin,
        String publicUrl,
        String mailFrom,
        String staffEmailDomain,
        Posting posting,
        Login login) {

    /** {@code emailCodes}: a code by email may replace the authenticator app's code (for staff without their phone). */
    public record Login(int maxFailures, int lockMinutes, int pendingMinutes, boolean emailCodes) {}

    public record Posting(int maxBackValueDays) {}
}
