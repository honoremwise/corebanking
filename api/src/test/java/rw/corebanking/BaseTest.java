package rw.corebanking;

import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.authentication;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.Set;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.RequestPostProcessor;
import rw.corebanking.security.Role;
import rw.corebanking.security.StaffPrincipal;
import rw.corebanking.staff.Staff;
import rw.corebanking.staff.StaffService;

@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
@Import(TestSupport.class)
public abstract class BaseTest {

    protected static final String PASSWORD = "correct horse battery staple";

    @Autowired
    protected MockMvc mvc;
    @Autowired
    protected ObjectMapper json;
    @Autowired
    protected StaffService staffService;
    @Autowired
    protected TestSupport.MutableClock clock;

    protected Staff newStaff(Role... roles) {
        return newStaff(false, roles);
    }

    protected Staff newStaff(boolean mustChangePassword, Role... roles) {
        String username = "t" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        Set<String> set = new java.util.TreeSet<>();
        for (Role r : roles) {
            set.add(r.name());
        }
        return staffService.create(username, "Test " + username, null, null, set, PASSWORD, mustChangePassword, "test");
    }

    /** Acts as a signed-in member of staff (the session check still reads their record). */
    protected RequestPostProcessor as(Staff s) {
        StaffPrincipal p = s.principal();
        return authentication(UsernamePasswordAuthenticationToken.authenticated(p, null, p.authorities()));
    }

    protected JsonNode body(MvcResult result) throws Exception {
        return json.readTree(result.getResponse().getContentAsString());
    }

    protected String write(Object value) throws Exception {
        return json.writeValueAsString(value);
    }
}
