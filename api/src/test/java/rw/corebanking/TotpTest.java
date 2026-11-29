package rw.corebanking;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import org.junit.jupiter.api.Test;
import rw.corebanking.security.Base32;
import rw.corebanking.security.Totp;

class TotpTest {

    /** RFC 6238, appendix B (SHA-1, 8 digits). */
    @Test
    void matchesTheRfcTestVectors() {
        byte[] key = "12345678901234567890".getBytes(StandardCharsets.US_ASCII);
        assertThat(Totp.code(key, 59 / 30, 8)).isEqualTo("94287082");
        assertThat(Totp.code(key, 1111111109L / 30, 8)).isEqualTo("07081804");
        assertThat(Totp.code(key, 1234567890L / 30, 8)).isEqualTo("89005924");
        assertThat(Totp.code(key, 2000000000L / 30, 8)).isEqualTo("69279037");
    }

    @Test
    void acceptsOneStepOfDriftAndNeverTheSameCodeTwice() {
        String secret = Base32.encode("12345678901234567890".getBytes(StandardCharsets.US_ASCII));
        assertThat(secret).isEqualTo("GEZDGNBVGY3TQOJQGEZDGNBVGY3TQOJQ");
        Instant now = Instant.ofEpochSecond(1234567890L);
        long step = Totp.step(now);
        String code = Totp.code(secret, step);
        assertThat(Totp.verify(secret, code, now, 0)).isEqualTo(step);
        assertThat(Totp.verify(secret, Totp.code(secret, step - 1), now, 0)).isEqualTo(step - 1);
        assertThat(Totp.verify(secret, Totp.code(secret, step - 2), now, 0)).isEqualTo(-1);
        assertThat(Totp.verify(secret, code, now, step)).isEqualTo(-1);  // already used
        assertThat(Totp.verify(secret, "12345", now, 0)).isEqualTo(-1);
        assertThat(Base32.decode(secret)).isEqualTo("12345678901234567890".getBytes(StandardCharsets.US_ASCII));
    }
}
