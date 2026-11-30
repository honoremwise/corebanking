package rw.corebanking;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;

import com.fasterxml.jackson.databind.JsonNode;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** Cheque books, stop payments and their lifting, on-us cheques paid or returned, and large cheques authorised first. */
class ChequeTest extends AccountTestSupport {

    String status(String account, int number) throws Exception {
        for (JsonNode c : ok(mvc.perform(get("/api/accounts/" + account + "/cheques").with(as(officer)))).get("cheques")) {
            if (c.get("number").asInt() == number) {
                return c.get("status").asText();
            }
        }
        return "UNUSED";
    }

    @Test
    void chequesArePaidStoppedOrReturned() throws Exception {
        products();
        String c = customer();
        String drawer = open(c, "CUR-" + suffix, Map.of());
        String savings = open(c, "SAV-" + suffix, Map.of());
        String payee = open(customer(), "CUR-" + suffix, Map.of());
        String drawerNumber = jdbc.queryForObject("SELECT number FROM accounts WHERE id = CAST(:id AS uuid)", Map.of("id", drawer), String.class);
        String payeeNumber = jdbc.queryForObject("SELECT number FROM accounts WHERE id = CAST(:id AS uuid)", Map.of("id", payee), String.class);
        cashIn(drawer, "300000");

        postAs(officer, "/api/accounts/" + savings + "/cheque-books", Map.of("leaves", 25)).andExpect(jsonPath("$.code").value("cheques_on_current_accounts"));
        JsonNode book = ok(postAs(officer, "/api/accounts/" + drawer + "/cheque-books", Map.of("leaves", 25)));
        int first = book.get("first_number").asInt();
        assertThat(book.get("last_number").asInt()).isEqualTo(first + 24);

        JsonNode paid = ok(postAs(officer, "/api/cheques/present", Map.of("drawer_account_number", drawerNumber, "cheque_number", first,
                "amount", "100000", "payee_account_number", payeeNumber)));
        assertThat(paid.get("ref").asText()).isNotBlank();
        assertThat(balance(payee)).isEqualTo("100000.00");
        assertThat(status(drawer, first)).isEqualTo("PAID");
        postAs(officer, "/api/cheques/present", Map.of("drawer_account_number", drawerNumber, "cheque_number", first, "amount", "1",
                "payee_account_number", payeeNumber)).andExpect(jsonPath("$.code").value("cheque_already_paid"));

        JsonNode bounced = ok(postAs(officer, "/api/cheques/present", Map.of("drawer_account_number", drawerNumber, "cheque_number", first + 1,
                "amount", "250000", "payee_account_number", payeeNumber)));
        assertThat(bounced.get("returned").asBoolean()).isTrue();
        assertThat(bounced.get("reason").asText()).isEqualTo("insufficient_funds");
        assertThat(status(drawer, first + 1)).isEqualTo("RETURNED");
        assertThat(ok(mvc.perform(get("/api/cheques/returned").with(as(manager)))).toString()).contains(drawerNumber);

        ok(postAs(officer, "/api/accounts/" + drawer + "/cheques/stop", Map.of("from_number", first + 2, "to_number", first + 3, "reason", "Lost")));
        postAs(officer, "/api/cheques/present", Map.of("drawer_account_number", drawerNumber, "cheque_number", first + 2, "amount", "1000",
                "payee_account_number", payeeNumber)).andExpect(jsonPath("$.code").value("cheque_stopped"));
        approve(manager, ok(postAs(officer, "/api/accounts/" + drawer + "/cheques/lift", Map.of("number", first + 2, "reason", "Found"))));
        assertThat(status(drawer, first + 2)).isEqualTo("UNUSED");
        assertThat(status(drawer, first + 3)).isEqualTo("STOPPED");

        cashIn(drawer, "6000000");
        JsonNode big = ok(postAs(officer, "/api/cheques/present", Map.of("drawer_account_number", drawerNumber, "cheque_number", first + 4,
                "amount", "5500000", "payee_account_number", payeeNumber)));
        assertThat(status(drawer, first + 4)).isEqualTo("PRESENTED");
        approve(manager, big);
        assertThat(status(drawer, first + 4)).isEqualTo("PAID");
        assertThat(balance(payee)).isEqualTo("5600000.00");
    }
}
