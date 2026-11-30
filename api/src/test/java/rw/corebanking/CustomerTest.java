package rw.corebanking;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.fasterxml.jackson.databind.JsonNode;
import java.time.LocalDate;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.test.web.servlet.ResultActions;
import rw.corebanking.calendar.BusinessDateService;
import rw.corebanking.security.Role;
import rw.corebanking.staff.Staff;

class CustomerTest extends BaseTest {

    @Autowired
    NamedParameterJdbcTemplate jdbc;
    @Autowired
    BusinessDateService days;

    UUID branch;

    @BeforeEach
    void branch() {
        branch = UUID.randomUUID();
        jdbc.update("INSERT INTO branches (id, code, name) VALUES (:id, :code, 'Test branch')", new MapSqlParameterSource()
                .addValue("id", branch).addValue("code", "T" + ThreadLocalRandom.current().nextInt(100000, 999999)));
    }

    private ResultActions postAs(Staff s, String url, Object body) throws Exception {
        return mvc.perform(post(url).with(as(s)).with(csrf()).contentType(MediaType.APPLICATION_JSON).content(write(body)));
    }

    /** A Rwandan national ID for someone born in that year: 1, the year, then 11 more digits. */
    private static String nationalId(int year) {
        return "1" + year + String.format("%011d", ThreadLocalRandom.current().nextLong(1, 99_999_999_999L));
    }

    private Map<String, Object> person(int birthYear) {
        Map<String, Object> c = new HashMap<>();
        c.put("type", "INDIVIDUAL");
        c.put("branch_id", branch.toString());
        c.put("first_name", "Aline");
        c.put("last_name", "Uwase");
        c.put("date_of_birth", birthYear + "-05-01");
        c.put("gender", "F");
        c.put("nationality", "RW");
        c.put("id_type", "NATIONAL_ID");
        c.put("id_number", nationalId(birthYear));
        c.put("phone", "0788 123 456");
        c.put("district", "Gasabo");
        c.put("source_of_funds", "Salary");
        return c;
    }

    private Map<String, Object> company(List<Map<String, Object>> owners) {
        Map<String, Object> c = new HashMap<>();
        c.put("type", "COMPANY");
        c.put("branch_id", branch.toString());
        c.put("legal_name", "Inzira Logistics Ltd");
        c.put("registration_number", "RDB" + ThreadLocalRandom.current().nextInt(100000, 999999));
        c.put("tin", "1" + ThreadLocalRandom.current().nextInt(10000000, 99999999));
        c.put("source_of_funds", "Trading income");
        c.put("beneficial_owners", owners);
        return c;
    }

    private static Map<String, Object> owner(String name, String nationality, String percent, boolean pep) {
        Map<String, Object> o = new HashMap<>();
        o.put("full_name", name);
        o.put("nationality", nationality);
        o.put("id_type", "PASSPORT");
        o.put("id_number", "PA" + ThreadLocalRandom.current().nextInt(1000000, 9999999));
        o.put("ownership_percent", percent);
        o.put("pep", pep);
        return o;
    }

    private JsonNode open(Staff s, Map<String, Object> customer) throws Exception {
        return body(postAs(s, "/api/customers", customer).andExpect(status().isCreated()).andReturn());
    }

    @Test
    void aCustomerIsActiveOnlyWhenComplianceApproves() throws Exception {
        Staff officer = newStaff(Role.CUSTOMER_SERVICE);
        Staff colleague = newStaff(Role.CUSTOMER_SERVICE);
        Staff compliance = newStaff(Role.COMPLIANCE);
        JsonNode opened = open(officer, person(1990));
        assertThat(opened.get("number").asText()).matches("C\\d{8}");
        assertThat(opened.get("status").asText()).isEqualTo("PENDING");
        assertThat(opened.get("risk_rating").asText()).isEqualTo("LOW");
        String id = opened.get("id").asText();
        String approval = opened.get("approval_id").asText();

        mvc.perform(get("/api/customers/" + id).with(as(compliance))).andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("PENDING")).andExpect(jsonPath("$.phone").value("+250788123456"))
                .andExpect(jsonPath("$.display_name").value("Aline Uwase"));
        postAs(officer, "/api/approvals/" + approval + "/approve", Map.of()).andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("own_request"));
        postAs(colleague, "/api/approvals/" + approval + "/approve", Map.of()).andExpect(status().isForbidden());
        postAs(compliance, "/api/approvals/" + approval + "/approve", Map.of()).andExpect(status().isOk())
                .andExpect(jsonPath("$.result_ref").value(opened.get("number").asText()));

        LocalDate today = days.current().date();
        mvc.perform(get("/api/customers/" + id).with(as(officer))).andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("ACTIVE"))
                .andExpect(jsonPath("$.kyc_review_due").value(today.plusYears(3).toString()))
                .andExpect(jsonPath("$.approval.status").value("APPROVED"));
        Integer views = jdbc.queryForObject("SELECT count(*) FROM audit_log WHERE action = 'customer.viewed' AND entity_id = :id",
                Map.of("id", id), Integer.class);
        assertThat(views).isEqualTo(2);

        mvc.perform(get("/api/customers").param("q", opened.get("number").asText()).with(as(officer)))
                .andExpect(status().isOk()).andExpect(jsonPath("$.items[0].id").value(id));
    }

    @Test
    void oneCustomerPerDocumentUntilARequestIsRejected() throws Exception {
        Staff officer = newStaff(Role.CUSTOMER_SERVICE);
        Staff compliance = newStaff(Role.COMPLIANCE);
        Map<String, Object> c = person(1985);
        JsonNode first = open(officer, c);
        postAs(officer, "/api/customers", c).andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("duplicate_customer"))
                .andExpect(jsonPath("$.field").value(first.get("number").asText()));
        postAs(compliance, "/api/approvals/" + first.get("approval_id").asText() + "/reject", Map.of("reason", "ID photo unreadable"))
                .andExpect(status().isOk());
        mvc.perform(get("/api/customers/" + first.get("id").asText()).with(as(compliance)))
                .andExpect(jsonPath("$.status").value("REJECTED")).andExpect(jsonPath("$.rejection_reason").value("ID photo unreadable"));
        open(officer, c);
    }

    @Test
    void theRulesOnIdentityAgeAndPoliticalExposure() throws Exception {
        Staff officer = newStaff(Role.CUSTOMER_SERVICE);
        Map<String, Object> wrongYear = person(1990);
        wrongYear.put("id_number", nationalId(1991));
        postAs(officer, "/api/customers", wrongYear).andExpect(jsonPath("$.code").value("national_id_birth_year"));

        Map<String, Object> young = person(days.current().date().getYear() - 17);   // the bank's processing date, which tests move
        postAs(officer, "/api/customers", young).andExpect(jsonPath("$.code").value("too_young"));

        Map<String, Object> pep = person(1970);
        pep.put("pep", true);
        postAs(officer, "/api/customers", pep).andExpect(jsonPath("$.code").value("pep_details_required"));
        pep.put("pep_details", "Member of parliament since 2018");
        assertThat(open(officer, pep).get("risk_rating").asText()).isEqualTo("HIGH");

        Map<String, Object> badPhone = person(1980);
        badPhone.put("phone", "12345");
        postAs(officer, "/api/customers", badPhone).andExpect(jsonPath("$.field").value("phone"));
    }

    @Test
    void aCompanyNamesItsOwners() throws Exception {
        Staff officer = newStaff(Role.BRANCH_MANAGER);
        postAs(officer, "/api/customers", company(List.of())).andExpect(jsonPath("$.code").value("owners_required"));
        postAs(officer, "/api/customers", company(List.of(owner("A", "RW", "60", false), owner("B", "RW", "50", false))))
                .andExpect(jsonPath("$.code").value("ownership_over_100"));
        JsonNode opened = open(officer, company(List.of(owner("Jean Bosco", "RW", "60", false), owner("Mary Achieng", "KE", "40", false))));
        assertThat(opened.get("risk_rating").asText()).isEqualTo("MEDIUM");
        Staff auditor = newStaff(Role.AUDITOR);
        mvc.perform(get("/api/customers/" + opened.get("id").asText()).with(as(auditor))).andExpect(status().isOk())
                .andExpect(jsonPath("$.beneficial_owners.length()").value(2))
                .andExpect(jsonPath("$.risk_reasons[0]").value("Company"));
        JsonNode pepOwner = open(officer, company(List.of(owner("Minister X", "RW", "30", true))));
        assertThat(pepOwner.get("risk_rating").asText()).isEqualTo("HIGH");
    }

    @Test
    void tellersFindCustomersButDoNotOpenThem() throws Exception {
        Staff teller = newStaff(Role.TELLER);
        Staff finance = newStaff(Role.FINANCE);
        postAs(teller, "/api/customers", person(1990)).andExpect(status().isForbidden());
        mvc.perform(get("/api/customers").with(as(teller))).andExpect(status().isOk());
        mvc.perform(get("/api/customers").with(as(finance))).andExpect(status().isForbidden());
    }

    private Map<String, Object> change(String reason, Map<String, Object> customer) {
        Map<String, Object> c = new HashMap<>();
        c.put("reason", reason);
        c.put("customer", customer);
        return c;
    }

    @Test
    void anActiveCustomerChangesOnlyWhenComplianceApproves() throws Exception {
        Staff officer = newStaff(Role.CUSTOMER_SERVICE);
        Staff compliance = newStaff(Role.COMPLIANCE);
        Map<String, Object> c = person(1975);
        JsonNode opened = open(officer, c);
        String id = opened.get("id").asText();
        postAs(officer, "/api/customers/" + id + "/changes", change("Moved", c)).andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("customer_not_active"));
        postAs(compliance, "/api/approvals/" + opened.get("approval_id").asText() + "/approve", Map.of()).andExpect(status().isOk());

        postAs(officer, "/api/customers/" + id + "/changes", change("No change", c)).andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.code").value("nothing_changed"));
        Map<String, Object> asCompany = new HashMap<>(c);
        asCompany.put("type", "COMPANY");
        postAs(officer, "/api/customers/" + id + "/changes", change("Type", asCompany)).andExpect(jsonPath("$.code").value("type_cannot_change"));

        Map<String, Object> changed = new HashMap<>(c);
        changed.put("phone", "0722 000 111");
        changed.put("pep", true);
        changed.put("pep_details", "Appointed to a ministry in 2026");
        JsonNode asked = body(postAs(officer, "/api/customers/" + id + "/changes", change("Customer brought new details", changed))
                .andExpect(status().isCreated()).andReturn());
        postAs(officer, "/api/customers/" + id + "/changes", change("Again", changed)).andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("change_waiting"));
        mvc.perform(get("/api/customers/" + id).with(as(compliance))).andExpect(jsonPath("$.phone").value("+250788123456"))
                .andExpect(jsonPath("$.pending_change.reason").value("Customer brought new details"))
                .andExpect(jsonPath("$.pending_change.changes[?(@.field == 'phone')].after").value("+250722000111"))
                .andExpect(jsonPath("$.pending_change.changes[?(@.field == 'risk_rating')].after").value("HIGH"));

        postAs(officer, "/api/approvals/" + asked.get("approval_id").asText() + "/approve", Map.of())
                .andExpect(jsonPath("$.code").value("own_request"));
        postAs(compliance, "/api/approvals/" + asked.get("approval_id").asText() + "/approve", Map.of()).andExpect(status().isOk());
        LocalDate today = days.current().date();
        mvc.perform(get("/api/customers/" + id).with(as(officer))).andExpect(jsonPath("$.phone").value("+250722000111"))
                .andExpect(jsonPath("$.risk_rating").value("HIGH")).andExpect(jsonPath("$.pep").value(true))
                .andExpect(jsonPath("$.kyc_review_due").value(today.plusYears(1).toString()))  // brought forward from 3 years
                .andExpect(jsonPath("$.pending_change").value(org.hamcrest.Matchers.nullValue()));
    }

    @Test
    void aCompanysOwnersChangeAndTheOldOnesAreKept() throws Exception {
        Staff officer = newStaff(Role.CUSTOMER_SERVICE);
        Staff compliance = newStaff(Role.COMPLIANCE);
        Map<String, Object> c = company(List.of(owner("First Owner", "RW", "100", false)));
        JsonNode opened = open(officer, c);
        String id = opened.get("id").asText();
        postAs(compliance, "/api/approvals/" + opened.get("approval_id").asText() + "/approve", Map.of()).andExpect(status().isOk());
        Map<String, Object> changed = new HashMap<>(c);
        changed.put("beneficial_owners", List.of(owner("First Owner", "RW", "50", false), owner("New Partner", "RW", "50", false)));
        JsonNode asked = body(postAs(officer, "/api/customers/" + id + "/changes", change("Shares sold", changed))
                .andExpect(status().isCreated()).andReturn());
        postAs(compliance, "/api/approvals/" + asked.get("approval_id").asText() + "/approve", Map.of()).andExpect(status().isOk());
        mvc.perform(get("/api/customers/" + id).with(as(officer))).andExpect(jsonPath("$.beneficial_owners.length()").value(2));
        Integer kept = jdbc.queryForObject("SELECT count(*) FROM beneficial_owners WHERE customer_id = :id AND removed_at IS NOT NULL",
                Map.of("id", UUID.fromString(id)), Integer.class);
        assertThat(kept).isEqualTo(1);
    }
}
