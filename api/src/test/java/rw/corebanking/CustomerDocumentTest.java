package rw.corebanking;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.fasterxml.jackson.databind.JsonNode;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.mock.web.MockMultipartFile;
import rw.corebanking.security.Role;
import rw.corebanking.staff.Staff;

class CustomerDocumentTest extends BaseTest {

    private static final byte[] PNG = {(byte) 0x89, 'P', 'N', 'G', 0x0D, 0x0A, 0x1A, 0x0A, 0, 0, 0, 13, 'I', 'H', 'D', 'R', 1, 2, 3, 4};

    @Autowired
    NamedParameterJdbcTemplate jdbc;

    private String customer(Staff officer) throws Exception {
        UUID branch = UUID.randomUUID();
        jdbc.update("INSERT INTO branches (id, code, name) VALUES (:id, :code, 'Docs branch')", new MapSqlParameterSource()
                .addValue("id", branch).addValue("code", "D" + ThreadLocalRandom.current().nextInt(100000, 999999)));
        Map<String, Object> c = new HashMap<>();
        c.put("type", "INDIVIDUAL");
        c.put("branch_id", branch.toString());
        c.put("first_name", "Eric");
        c.put("last_name", "Mugabo");
        c.put("date_of_birth", "1992-03-03");
        c.put("nationality", "RW");
        c.put("id_type", "NATIONAL_ID");
        c.put("id_number", "11992" + String.format("%011d", ThreadLocalRandom.current().nextLong(1, 99_999_999_999L)).substring(0, 11));
        c.put("source_of_funds", "Salary");
        JsonNode opened = body(mvc.perform(post("/api/customers").with(as(officer)).with(csrf())
                .contentType(MediaType.APPLICATION_JSON).content(write(c))).andExpect(status().isCreated()).andReturn());
        return opened.get("id").asText();
    }

    @Test
    void anIdScanIsStoredEncryptedAndEveryLookIsRecorded() throws Exception {
        Staff officer = newStaff(Role.CUSTOMER_SERVICE);
        Staff auditor = newStaff(Role.AUDITOR);
        Staff teller = newStaff(Role.TELLER);
        String id = customer(officer);

        JsonNode doc = body(mvc.perform(multipart("/api/customers/" + id + "/documents")
                        .file(new MockMultipartFile("file", "../../front of ID.png", "image/png", PNG))
                        .param("kind", "NATIONAL_ID").param("description", "Front").with(as(officer)).with(csrf()))
                .andExpect(status().isCreated()).andExpect(jsonPath("$.file_name").value("front of ID.png"))
                .andExpect(jsonPath("$.content_type").value("image/png")).andReturn());
        String docId = doc.get("id").asText();

        byte[] stored = jdbc.queryForObject("SELECT content FROM customer_documents WHERE id = :id", Map.of("id", UUID.fromString(docId)), byte[].class);
        assertThat(stored).isNotEqualTo(PNG);
        assertThat(new String(stored, StandardCharsets.ISO_8859_1)).doesNotContain("PNG");

        byte[] back = mvc.perform(get("/api/customers/" + id + "/documents/" + docId).with(as(auditor)))
                .andExpect(status().isOk()).andExpect(header().string("Content-Type", "image/png"))
                .andExpect(header().string("Cache-Control", org.hamcrest.Matchers.containsString("no-store")))
                .andExpect(header().string("Content-Security-Policy", org.hamcrest.Matchers.startsWith("sandbox")))
                .andReturn().getResponse().getContentAsByteArray();
        assertThat(Arrays.equals(back, PNG)).isTrue();
        Integer looks = jdbc.queryForObject("SELECT count(*) FROM audit_log WHERE action = 'customer.document_viewed' AND entity_id = :id",
                Map.of("id", id), Integer.class);
        assertThat(looks).isEqualTo(1);

        mvc.perform(get("/api/customers/" + id).with(as(officer))).andExpect(jsonPath("$.documents[0].kind").value("NATIONAL_ID"));
        mvc.perform(multipart("/api/customers/" + id + "/documents").file(new MockMultipartFile("file", "x.png", "image/png", PNG))
                .param("kind", "NATIONAL_ID").with(as(teller)).with(csrf())).andExpect(status().isForbidden());
    }

    @Test
    void onlyRealPdfJpegOrPngFiles() throws Exception {
        Staff officer = newStaff(Role.CUSTOMER_SERVICE);
        String id = customer(officer);
        mvc.perform(multipart("/api/customers/" + id + "/documents")
                        .file(new MockMultipartFile("file", "id.png", "image/png", "<html><script>alert(1)</script>".getBytes(StandardCharsets.UTF_8)))
                        .param("kind", "NATIONAL_ID").with(as(officer)).with(csrf()))
                .andExpect(status().isUnprocessableEntity()).andExpect(jsonPath("$.code").value("unsupported_file"));
        mvc.perform(multipart("/api/customers/" + id + "/documents")
                        .file(new MockMultipartFile("file", "cert.exe", "application/octet-stream", "%PDF-1.7 rest".getBytes(StandardCharsets.UTF_8)))
                        .param("kind", "CERTIFICATE_OF_INCORPORATION").with(as(officer)).with(csrf()))
                .andExpect(status().isCreated()).andExpect(jsonPath("$.file_name").value("cert.pdf"))
                .andExpect(jsonPath("$.content_type").value("application/pdf"));
        mvc.perform(multipart("/api/customers/" + id + "/documents").file(new MockMultipartFile("file", "x.png", "image/png", PNG))
                .param("kind", "SELFIE").with(as(officer)).with(csrf())).andExpect(jsonPath("$.code").value("invalid_document_kind"));
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> jdbc.update(
                "UPDATE customer_documents SET description = 'x' WHERE customer_id = :id", Map.of("id", UUID.fromString(id))))
                .isInstanceOf(org.springframework.dao.DataAccessException.class);  // documents are never changed
    }
}
