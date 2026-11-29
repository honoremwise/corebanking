package rw.corebanking;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.web.servlet.MvcResult;

/**
 * The screens get their CSRF token in the cb_csrf cookie. Checked in a fresh application: spring-security-test's
 * csrf() swaps the cookie store for a test store for the rest of a shared context, so this would depend on which
 * test class ran first.
 */
@DirtiesContext(classMode = DirtiesContext.ClassMode.BEFORE_CLASS)
class CsrfCookieTest extends BaseTest {

    @Test
    void theScreensGetTheirTokenInACookieAndChangesNeedIt() throws Exception {
        MvcResult state = mvc.perform(get("/api/auth/state")).andExpect(status().isOk()).andReturn();
        assertThat(state.getResponse().getHeaders("Set-Cookie")).anyMatch(c -> c.startsWith("cb_csrf=") && c.contains("SameSite=Strict"));
        mvc.perform(post("/api/auth/login").contentType(MediaType.APPLICATION_JSON)
                .content(write(Map.of("username", "someone", "password", "a long password here")))).andExpect(status().isForbidden());
    }
}
