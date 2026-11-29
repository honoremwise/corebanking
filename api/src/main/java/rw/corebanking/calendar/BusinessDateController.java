package rw.corebanking.calendar;

import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import rw.corebanking.security.CurrentStaff;

@RestController
@RequestMapping("/api/business-date")
public class BusinessDateController {

    private final BusinessDateService days;

    public BusinessDateController(BusinessDateService days) {
        this.days = days;
    }

    @GetMapping
    public BusinessDateService.Day current() {
        return days.current();
    }

    /** End of day: closes the business date and opens the next one. */
    @PostMapping("/close")
    @PreAuthorize("hasRole('OPERATIONS')")
    public BusinessDateService.Day close() {
        return days.close(CurrentStaff.get().username());
    }
}
