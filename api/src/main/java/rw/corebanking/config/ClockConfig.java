package rw.corebanking.config;

import java.time.Clock;
import java.time.ZoneId;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration
public class ClockConfig {

    /** The bank's clock, in its time zone. Tests replace it to move time forward. */
    @Bean
    public Clock clock(CoreProperties props) {
        return Clock.system(ZoneId.of(props.timeZone()));
    }
}
