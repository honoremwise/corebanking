package rw.corebanking;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;

import com.fasterxml.jackson.databind.JsonNode;
import java.time.Duration;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import rw.corebanking.calendar.BusinessDateService;
import rw.corebanking.security.Role;
import rw.corebanking.staff.Staff;

/** AML: alerts from the day's entries at close of business, their review, the cash report, rule changes, the KYC review queue. */
class AmlTest extends AccountTestSupport {

    @Autowired
    BusinessDateService days;

    @AfterEach
    void standardCalendar() {
        jdbc.update("UPDATE bank_calendar SET working_days = '1,2,3,4,5', max_days_ahead = 4, back_value_days = 30", Map.of());
    }

    Map<String, JsonNode> alertsFor(String customer) throws Exception {
        Map<String, JsonNode> out = new HashMap<>();
        ok(mvc.perform(get("/api/aml/alerts").param("customer", customer).with(as(compliance)))).forEach(a -> out.put(a.get("rule").asText(), a));
        return out;
    }

    @Test
    void largeAndStructuredCashRaiseAlertsThatComplianceReviews() throws Exception {
        jdbc.update("UPDATE bank_calendar SET working_days = '1,2,3,4,5,6,7', max_days_ahead = 4", Map.of());
        Staff ops = newStaff(Role.OPERATIONS);
        LocalDate p = days.current().date();
        LocalDate s = days.systemDate();
        if (p.isAfter(s)) {
            clock.advance(Duration.ofDays(ChronoUnit.DAYS.between(s, p)));
        }
        products();
        String c = customer();
        String current = open(c, "CUR-" + suffix, Map.of());
        String savings = open(c, "SAV-" + suffix, Map.of());
        cashIn(current, "12000000");                 // one large deposit
        for (int i = 0; i < 3; i++) {
            cashIn(savings, "2000000");              // three smaller ones, 6,000,000 in all
        }
        ok(postAs(ops, "/api/business-date/move", Map.of("to", p.plusDays(1).toString())));

        Map<String, JsonNode> alerts = alertsFor(c);
        assertThat(alerts).containsKeys("LARGE_CASH", "STRUCTURING");
        assertThat(alerts.get("LARGE_CASH").get("account_id").asText()).isEqualTo(current);
        assertThat(alerts.get("STRUCTURING").get("amount").asText()).isEqualTo("6000000.00");

        String large = alerts.get("LARGE_CASH").get("id").asText();
        String structuring = alerts.get("STRUCTURING").get("id").asText();
        postAs(compliance, "/api/aml/alerts/" + structuring + "/decide", Map.of("outcome", "REPORTED", "note", "Unexplained"))
                .andExpect(jsonPath("$.code").value("str_reference_required"));
        ok(postAs(compliance, "/api/aml/alerts/" + structuring + "/decide", Map.of("outcome", "REPORTED", "note", "Unexplained",
                "str_reference", "FIU-2026-0042")));
        ok(postAs(compliance, "/api/aml/alerts/" + large + "/decide", Map.of("outcome", "CLOSED", "note", "Sale of land, deed seen")));
        postAs(compliance, "/api/aml/alerts/" + large + "/decide", Map.of("outcome", "CLOSED", "note", "Again"))
                .andExpect(jsonPath("$.code").value("alert_not_open"));
        assertThat(alertsFor(c).get("STRUCTURING").get("status").asText()).isEqualTo("REPORTED");

        JsonNode report = ok(mvc.perform(get("/api/aml/cash-report").param("from", p.toString()).param("to", p.toString()).with(as(compliance))));
        assertThat(report.get("rows").toString()).contains("12000000.00");
        mvc.perform(get("/api/aml/alerts").with(as(officer))).andExpect(jsonPath("$.code").value("forbidden"));
    }

    @Test
    void ruleThresholdsChangeWithASecondComplianceOfficer() throws Exception {
        Staff compliance2 = newStaff(Role.COMPLIANCE);
        List<Map<String, Object>> rules = List.of(Map.of("code", "LARGE_CASH", "threshold", "10000000", "enabled", true));
        JsonNode asked = ok(mvc.perform(put("/api/aml/rules").with(as(compliance)).with(csrf()).contentType(MediaType.APPLICATION_JSON).content(write(rules))));
        postAs(compliance, "/api/approvals/" + asked.get("approval_id").asText() + "/approve", Map.of()).andExpect(jsonPath("$.code").value("own_request"));
        approve(compliance2, asked);
    }

    @Test
    void customersComeUpForKycReviewAndEachReviewSetsTheNextDate() throws Exception {
        String c = customer();
        LocalDate today = days.current().date();
        jdbc.update("UPDATE customers SET kyc_review_due = :d WHERE id = :id", Map.of("d", today.minusDays(1), "id", UUID.fromString(c)));
        boolean listed = false;
        for (JsonNode q : ok(mvc.perform(get("/api/kyc/reviews").with(as(compliance))))) {
            if (q.get("id").asText().equals(c)) {
                listed = true;
                assertThat(q.get("overdue").asBoolean()).isTrue();
            }
        }
        assertThat(listed).isTrue();
        postAs(officer, "/api/customers/" + c + "/kyc-review", Map.of("note", "x")).andExpect(jsonPath("$.code").value("forbidden"));
        JsonNode r = ok(postAs(compliance, "/api/customers/" + c + "/kyc-review", Map.of("note", "ID and address confirmed; no change")));
        String risk = jdbc.queryForObject("SELECT risk_rating FROM customers WHERE id = :id", Map.of("id", UUID.fromString(c)), String.class);
        int years = switch (risk) { case "HIGH" -> 1; case "MEDIUM" -> 2; default -> 3; };
        assertThat(r.get("next_due").asText()).isEqualTo(today.plusYears(years).toString());
        assertThat(ok(mvc.perform(get("/api/customers/" + c + "/kyc-reviews").with(as(compliance))))).hasSize(1);
    }
}
