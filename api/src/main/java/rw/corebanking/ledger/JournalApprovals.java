package rw.corebanking.ledger;

import com.fasterxml.jackson.databind.JsonNode;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import rw.corebanking.approval.ApprovalHandler;
import rw.corebanking.common.ApiException;
import rw.corebanking.gl.GlAccounts;
import rw.corebanking.security.Role;
import rw.corebanking.security.StaffPrincipal;

/** What approving a manual journal or a reversal does: posts it, with both people on the entry. */
@Configuration
public class JournalApprovals {

    @Bean
    public ApprovalHandler manualJournal(LedgerService ledger, GlAccounts accounts) {
        return new ApprovalHandler() {
            @Override
            public String kind() {
                return "MANUAL_JOURNAL";
            }

            @Override
            public Role checkerRole() {
                return Role.FINANCE;
            }

            @Override
            public String apply(JsonNode payload, UUID makerId, StaffPrincipal checker) {
                List<LedgerService.Line> lines = new ArrayList<>();
                for (JsonNode l : payload.get("lines")) {
                    UUID gl = accounts.byCode(l.get("gl_code").asText())
                            .orElseThrow(() -> ApiException.invalid("unknown_account", "lines")).id();
                    lines.add(new LedgerService.Line(gl, amount(l.get("debit")), amount(l.get("credit")), text(l.get("narrative"))));
                }
                String valueDate = text(payload.get("value_date"));
                String branch = text(payload.get("branch_id"));
                return ledger.post(new LedgerService.Posting(payload.get("narrative").asText(), "MANUAL",
                        valueDate == null ? null : LocalDate.parse(valueDate), branch == null ? null : UUID.fromString(branch),
                        makerId, checker.id(), null, lines)).ref();
            }
        };
    }

    @Bean
    public ApprovalHandler reversal(LedgerService ledger) {
        return new ApprovalHandler() {
            @Override
            public String kind() {
                return "REVERSAL";
            }

            @Override
            public Role checkerRole() {
                return Role.FINANCE;
            }

            @Override
            public String apply(JsonNode payload, UUID makerId, StaffPrincipal checker) {
                return ledger.reverse(payload.get("ref").asText(), payload.get("reason").asText(), makerId, checker.id()).ref();
            }
        };
    }

    private static BigDecimal amount(JsonNode node) {
        return node == null || node.isNull() ? null : new BigDecimal(node.asText());
    }

    private static String text(JsonNode node) {
        return node == null || node.isNull() ? null : node.asText();
    }
}
