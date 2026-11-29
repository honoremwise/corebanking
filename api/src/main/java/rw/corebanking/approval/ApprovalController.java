package rw.corebanking.approval;

import jakarta.validation.constraints.Size;
import java.util.List;
import java.util.UUID;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import rw.corebanking.security.CurrentStaff;

@RestController
@RequestMapping("/api/approvals")
public class ApprovalController {

    private final ApprovalService approvals;

    public ApprovalController(ApprovalService approvals) {
        this.approvals = approvals;
    }

    public record Decision(@Size(max = 300) String reason) {}

    @GetMapping
    public List<ApprovalService.Approval> list(@RequestParam(required = false) String status) {
        return approvals.list(status == null || status.isBlank() ? null : status.toUpperCase(), CurrentStaff.get());
    }

    @PostMapping("/{id}/approve")
    public ApprovalService.Approval approve(@PathVariable UUID id) {
        return approvals.approve(id, CurrentStaff.get());
    }

    @PostMapping("/{id}/reject")
    public ApprovalService.Approval reject(@PathVariable UUID id, @RequestBody(required = false) Decision data) {
        return approvals.reject(id, data == null ? null : data.reason(), CurrentStaff.get());
    }
}
