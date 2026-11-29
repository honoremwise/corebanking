package rw.corebanking;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import org.springframework.boot.autoconfigure.flyway.FlywayMigrationStrategy;
import org.springframework.mail.SimpleMailMessage;
import org.springframework.mail.javamail.JavaMailSenderImpl;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;

@TestConfiguration
public class TestSupport {

    /** A clock tests can move forward (authenticator codes, lockouts, business days). */
    public static class MutableClock extends Clock {
        private Instant now = Instant.now();
        private final ZoneId zone = ZoneId.of("Africa/Kigali");

        public synchronized void advance(Duration by) {
            now = now.plus(by);
        }

        @Override
        public ZoneId getZone() {
            return zone;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public synchronized Instant instant() {
            return now;
        }
    }

    @Bean
    @Primary
    public MutableClock testClock() {
        return new MutableClock();
    }

    /** A clean database for each test run (the journal's rows cannot be deleted, but the schema can be dropped). */
    @Bean
    public FlywayMigrationStrategy cleanFirst() {
        return flyway -> {
            flyway.clean();
            flyway.migrate();
        };
    }

    /** Keeps the messages the core would have emailed, so tests can read them. */
    public static class RecordingMailSender extends JavaMailSenderImpl {
        public final List<SimpleMailMessage> sent = new CopyOnWriteArrayList<>();

        @Override
        public void send(SimpleMailMessage... messages) {
            sent.addAll(List.of(messages));
        }
    }

    @Bean
    public RecordingMailSender mailSender() {
        return new RecordingMailSender();
    }
}
