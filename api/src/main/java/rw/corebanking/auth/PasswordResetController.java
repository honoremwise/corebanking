package rw.corebanking.auth;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import java.util.Map;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** Forgotten passwords: ask for a link by email, then set a new password with it. */
@RestController
@RequestMapping("/api/auth")
public class PasswordResetController {

    public record Forgot(@NotBlank @Size(max = 40) String username) {}

    public record Reset(@NotBlank @Size(max = 100) String token, @NotBlank @Size(max = 128) String newPassword) {}

    private final PasswordResets resets;

    public PasswordResetController(PasswordResets resets) {
        this.resets = resets;
    }

    /** Always the same answer, so it does not tell who has an account. */
    @PostMapping("/forgot")
    public Map<String, Object> forgot(@Valid @RequestBody Forgot data) {
        resets.request(data.username());
        return Map.of("sent", true);
    }

    @PostMapping("/reset")
    public Map<String, Object> reset(@Valid @RequestBody Reset data) {
        resets.reset(data.token(), data.newPassword());
        return Map.of("done", true);
    }
}
