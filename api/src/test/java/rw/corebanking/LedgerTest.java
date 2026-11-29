package rw.corebanking;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.fasterxml.jackson.databind.JsonNode;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataAccessException;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.transaction.support.TransactionTemplate;
import rw.corebanking.calendar.BusinessDateService;
import rw.corebanking.ledger.LedgerService;
import rw.corebanking.security.Role;
import rw.corebanking.staff.Staff;

class LedgerTest extends BaseTest {

    @Autowired
    NamedParameterJdbcTemplate jdbc;
    @Autowired
    TransactionTemplate tx;
    @Autowired
    BusinessDateService days;
    @Autowired
    LedgerService ledger;

    private ResultActions postAs(Staff s, String url, Object body) throws Exception {
        return mvc.perform(post(url).with(as(s)).with(csrf()).contentType(MediaType.APPLICATION_JSON).content(write(body)));
    }

    private static Map<String, Object> line(String code, String debit, String credit) {
        Map<String, Object> l = new HashMap<>();
        l.put("gl_code", code);
        l.put("debit", debit);
        l.put("credit", credit);
        return l;
    }

    private static Map<String, Object> journal(String narrative, List<Map<String, Object>> lines) {
        return Map.of("narrative", narrative, "lines", lines);
    }

    @Test
    void aManualJournalIsPostedOnlyWhenAnotherFinanceOfficerApprovesIt() throws Exception {
        Staff maker = newStaff(Role.FINANCE);
        Staff checker = newStaff(Role.FINANCE);
        Staff admin = newStaff(Role.ADMIN);
        Staff auditor = newStaff(Role.AUDITOR);

        // The rules, checked when the request is made.
        postAs(maker, "/api/journal/requests", journal("Unbalanced", List.of(line("1600", "100", null), line("2400", null, "90"))))
                .andExpect(status().isUnprocessableEntity()).andExpect(jsonPath("$.code").value("not_balanced"));
        postAs(maker, "/api/journal/requests", journal("Customer money", List.of(line("1600", "100", null), line("2010", null, "100"))))
                .andExpect(jsonPath("$.code").value("system_account")).andExpect(jsonPath("$.field").value("lines.1.gl_code"));
        postAs(maker, "/api/journal/requests", journal("Heading", List.of(line("1", "100", null), line("2400", null, "100"))))
                .andExpect(jsonPath("$.code").value("account_not_postable"));
        postAs(maker, "/api/journal/requests", journal("Fractions", List.of(line("1600", "100.005", null), line("2400", null, "100.005"))))
                .andExpect(jsonPath("$.code").value("invalid_amount"));
        postAs(maker, "/api/journal/requests", journal("Both sides", List.of(line("1600", "100", "100"), line("2400", null, "100"))))
                .andExpect(jsonPath("$.code").value("debit_or_credit"));
        postAs(admin, "/api/journal/requests", journal("Not finance", List.of(line("1600", "100", null), line("2400", null, "100"))))
                .andExpect(status().isForbidden());

        JsonNode asked = body(postAs(maker, "/api/journal/requests",
                journal("Office rent prepaid", List.of(line("1600", "1500000", null), line("2400", null, "1500000.00"))))
                .andExpect(status().isCreated()).andReturn());
        String approval = asked.get("approval_id").asText();

        postAs(maker, "/api/approvals/" + approval + "/approve", Map.of())
                .andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("own_request"));
        postAs(admin, "/api/approvals/" + approval + "/approve", Map.of()).andExpect(status().isForbidden());
        JsonNode approved = body(postAs(checker, "/api/approvals/" + approval + "/approve", Map.of())
                .andExpect(status().isOk()).andExpect(jsonPath("$.status").value("APPROVED")).andReturn());
        String ref = approved.get("result_ref").asText();
        assertThat(ref).startsWith("JE");
        postAs(checker, "/api/approvals/" + approval + "/approve", Map.of()).andExpect(jsonPath("$.code").value("already_decided"));

        mvc.perform(get("/api/journal/" + ref).with(as(auditor))).andExpect(status().isOk())
                .andExpect(jsonPath("$.lines.length()").value(2))
                .andExpect(jsonPath("$.maker").value(maker.fullName()))
                .andExpect(jsonPath("$.checker").value(checker.fullName()))
                .andExpect(jsonPath("$.lines[0].debit").value("1500000.00"));

        // A reversal goes through the same approval; an entry is reversed once, and a reversal is not reversed.
        String rev = body(postAs(maker, "/api/journal/" + ref + "/reverse", Map.of("reason", "Posted twice"))
                .andExpect(status().isCreated()).andReturn()).get("approval_id").asText();
        String reversalRef = body(postAs(checker, "/api/approvals/" + rev + "/approve", Map.of()).andReturn()).get("result_ref").asText();
        mvc.perform(get("/api/journal/" + reversalRef).with(as(auditor)))
                .andExpect(jsonPath("$.reversal_of").value(ref))
                .andExpect(jsonPath("$.lines[0].credit").value("1500000.00"));
        postAs(maker, "/api/journal/" + ref + "/reverse", Map.of("reason", "Again")).andExpect(jsonPath("$.code").value("already_reversed"));
        postAs(maker, "/api/journal/" + reversalRef + "/reverse", Map.of("reason", "Undo")).andExpect(jsonPath("$.code").value("is_a_reversal"));

        // The trial balance balances.
        mvc.perform(get("/api/reports/trial-balance").with(as(auditor))).andExpect(status().isOk())
                .andExpect(jsonPath("$.totals[0].currency").value("RWF"))
                .andExpect(jsonPath("$.totals[0].balanced").value(true));
    }

    @Test
    void aRequestCanBeRejectedWithAReasonOrWithdrawn() throws Exception {
        Staff maker = newStaff(Role.FINANCE);
        Staff checker = newStaff(Role.FINANCE);
        Map<String, Object> j = journal("Fee income", List.of(line("1600", "200", null), line("4100", null, "200")));
        String first = body(postAs(maker, "/api/journal/requests", j).andReturn()).get("approval_id").asText();
        postAs(checker, "/api/approvals/" + first + "/reject", Map.of()).andExpect(jsonPath("$.code").value("reason_required"));
        postAs(checker, "/api/approvals/" + first + "/reject", Map.of("reason", "No invoice attached"))
                .andExpect(jsonPath("$.status").value("REJECTED")).andExpect(jsonPath("$.reason").value("No invoice attached"));
        String second = body(postAs(maker, "/api/journal/requests", j).andReturn()).get("approval_id").asText();
        postAs(maker, "/api/approvals/" + second + "/reject", Map.of()).andExpect(jsonPath("$.status").value("CANCELLED"));
        mvc.perform(get("/api/approvals").param("status", "pending").with(as(checker))).andExpect(status().isOk());
    }

    @Test
    void theDatabaseRefusesToChangeTheJournalOrBookAnUnbalancedEntry() {
        Staff maker = newStaff(Role.FINANCE);
        Staff checker = newStaff(Role.FINANCE);
        LocalDate day = days.current().date();
        UUID other = jdbc.queryForObject("SELECT id FROM gl_accounts WHERE code = '1600'", Map.of(), UUID.class);
        UUID liability = jdbc.queryForObject("SELECT id FROM gl_accounts WHERE code = '2400'", Map.of(), UUID.class);
        ledger.post(new LedgerService.Posting("A real entry", "MANUAL", null, null, maker.id(), checker.id(), null,
                List.of(new LedgerService.Line(other, new BigDecimal("10"), null, null),
                        new LedgerService.Line(liability, null, new BigDecimal("10"), null))));
        assertThatThrownBy(() -> jdbc.update("UPDATE journal_lines SET debit = debit WHERE id > 0", Map.of()))
                .isInstanceOf(DataAccessException.class);
        assertThatThrownBy(() -> jdbc.update("DELETE FROM audit_log WHERE id > 0", Map.of()))
                .isInstanceOf(DataAccessException.class);
        assertThatThrownBy(() -> tx.executeWithoutResult(status -> {
            Long id = jdbc.queryForObject("""
                    INSERT INTO journal_entries (ref, business_date, value_date, narrative, source, maker_id)
                    VALUES ('TEST-UNBALANCED', :d, :d, 'x', 'MANUAL', :maker) RETURNING id
                    """, new MapSqlParameterSource().addValue("d", day).addValue("maker", maker.id()), Long.class);
            String gl = "(SELECT id FROM gl_accounts WHERE code = '1600')";
            jdbc.update("INSERT INTO journal_lines (entry_id, gl_account_id, currency, debit) VALUES (:id, " + gl + ", 'RWF', 10)", Map.of("id", id));
            jdbc.update("INSERT INTO journal_lines (entry_id, gl_account_id, currency, credit) VALUES (:id, " + gl + ", 'RWF', 9)", Map.of("id", id));
        })).isInstanceOf(RuntimeException.class);  // refused when the transaction commits
        Integer found = jdbc.queryForObject("SELECT count(*) FROM journal_entries WHERE ref = 'TEST-UNBALANCED'", Map.of(), Integer.class);
        assertThat(found).isZero();
    }
}
