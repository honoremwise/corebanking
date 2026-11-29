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
        Posting posting,
        Login login) {

    public record Login(int maxFailures, int lockMinutes, int pendingMinutes) {}

    public record Posting(int maxBackValueDays) {}
}
