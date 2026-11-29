package rw.corebanking.config;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.autoconfigure.flyway.FlywayMigrationStrategy;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * "reset-demo": wipes every table and builds them again, before the demo is seeded. Refused unless the installation
 * is in test mode (CORE_TEST_MODE=true), checked before anything is touched.
 */
@Configuration
@ConditionalOnProperty("corebanking.reset-database")
public class DemoReset {

    @Bean
    public FlywayMigrationStrategy wipeThenMigrate(CoreProperties props) {
        return flyway -> {
            if (!props.testMode()) {
                throw new IllegalStateException("reset-demo wipes every record: it runs only with CORE_TEST_MODE=true. Nothing was changed.");
            }
            flyway.clean();
            flyway.migrate();
        };
    }
}
