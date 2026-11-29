package rw.corebanking;

import java.util.Set;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.autoconfigure.security.servlet.UserDetailsServiceAutoConfiguration;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.context.properties.ConfigurationPropertiesScan;
import org.springframework.context.ConfigurableApplicationContext;
import rw.corebanking.cli.Commands;

/**
 * Nezal Corebanking, for a commercial bank. One installation serves one bank.
 *
 * <p>Started with no arguments it serves the API. With a command it runs that command and stops:
 * {@code migrate} (brings the database up to date, signed in as the owner of the tables), {@code reset-demo} (test
 * mode only: wipes the database and seeds the demo again), {@code create-admin}
 * (the first administrator: there are no default accounts) or {@code seed-demo} (made-up branches, staff and
 * opening balances for a demonstration).
 */
@SpringBootApplication(exclude = UserDetailsServiceAutoConfiguration.class)
@ConfigurationPropertiesScan
public class CoreBankingApplication {

    private static final Set<String> COMMANDS = Set.of("migrate", "reset-demo", "create-admin", "seed-demo");

    public static void main(String[] args) {
        if (args.length > 0 && COMMANDS.contains(args[0])) {
            if ("migrate".equals(args[0]) || "reset-demo".equals(args[0])) {
                System.setProperty("spring.flyway.enabled", "true");  // above application.yml, which keeps it off
            }
            if ("reset-demo".equals(args[0])) {
                System.setProperty("spring.flyway.clean-disabled", "false");
                System.setProperty("corebanking.reset-database", "true");  // DemoReset: only in test mode
            }
            ConfigurableApplicationContext context = new SpringApplicationBuilder(CoreBankingApplication.class)
                    .web(WebApplicationType.NONE)
                    .run(args);
            int code = context.getBean(Commands.class).run(args);
            context.close();
            System.exit(code);
        }
        new SpringApplicationBuilder(CoreBankingApplication.class).run(args);
    }
}
