package rw.corebanking.staff;

import jakarta.validation.Valid;
import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import java.time.Instant;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import rw.corebanking.security.CurrentStaff;
import rw.corebanking.security.Role;

@RestController
@RequestMapping("/api/staff")
@PreAuthorize("hasRole('ADMIN')")
public class StaffController {

    private final StaffService service;
    private final StaffRepository staff;
    private final java.time.Clock clock;

    public StaffController(StaffService service, StaffRepository staff, java.time.Clock clock) {
        this.service = service;
        this.staff = staff;
        this.clock = clock;
    }

    public record StaffView(UUID id, String username, String fullName, String email, UUID branchId, Set<Role> roles,
                            boolean active, boolean mfaEnabled, boolean mustChangePassword, boolean locked,
                            Instant lastLoginAt, Instant createdAt) {}

    public record NewStaff(@NotBlank @Size(max = 40) String username, @NotBlank @Size(max = 120) String fullName,
                           @Email @Size(max = 254) String email, UUID branchId, @NotNull Set<Role> roles,
                           @NotBlank String oneTimePassword) {}

    public record StaffChange(@NotBlank @Size(max = 120) String fullName, @Email @Size(max = 254) String email,
                              UUID branchId, @NotNull Set<Role> roles) {}

    public record NewPassword(@NotBlank String oneTimePassword) {}

    @GetMapping
    public List<StaffView> list() {
        return staff.all().stream().map(this::view).toList();
    }

    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    public StaffView create(@Valid @RequestBody NewStaff data) {
        return view(service.create(data.username(), data.fullName(), data.email(), data.branchId(), data.roles(),
                data.oneTimePassword(), true, CurrentStaff.get().username()));
    }

    @PutMapping("/{id}")
    public StaffView update(@PathVariable UUID id, @Valid @RequestBody StaffChange data) {
        return view(service.update(CurrentStaff.get(), id, data.fullName(), data.email(), data.branchId(), data.roles()));
    }

    @PostMapping("/{id}/deactivate")
    public StaffView deactivate(@PathVariable UUID id) {
        return view(service.setActive(CurrentStaff.get(), id, false));
    }

    @PostMapping("/{id}/activate")
    public StaffView activate(@PathVariable UUID id) {
        return view(service.setActive(CurrentStaff.get(), id, true));
    }

    @PostMapping("/{id}/unlock")
    public StaffView unlock(@PathVariable UUID id) {
        return view(service.unlock(id));
    }

    @PostMapping("/{id}/reset-mfa")
    public StaffView resetMfa(@PathVariable UUID id) {
        return view(service.resetMfa(CurrentStaff.get(), id));
    }

    @PostMapping("/{id}/reset-password")
    public StaffView resetPassword(@PathVariable UUID id, @Valid @RequestBody NewPassword data) {
        return view(service.resetPassword(CurrentStaff.get(), id, data.oneTimePassword()));
    }

    private StaffView view(Staff s) {
        return new StaffView(s.id(), s.username(), s.fullName(), s.email(), s.branchId(), s.roles(), s.active(),
                s.mfaEnabled(), s.mustChangePassword(), s.lockedAt(clock.instant()), s.lastLoginAt(), s.createdAt());
    }
}
