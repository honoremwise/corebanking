package rw.corebanking.approval;

import com.fasterxml.jackson.databind.JsonNode;
import java.util.UUID;
import rw.corebanking.security.Role;
import rw.corebanking.security.StaffPrincipal;

/** Carries out one kind of change once a second person approves it. */
public interface ApprovalHandler {

    String kind();

    /** The built-in role that may approve when this kind first appears (afterwards roles are changed as data). */
    Role checkerRole();

    /** The permission needed to approve (never the person who asked). */
    default String permission() {
        return rw.corebanking.security.Permission.APPROVE + kind();
    }

    /** Makes the change; returns a reference to what it made (e.g. a journal entry's reference). */
    String apply(JsonNode payload, UUID makerId, StaffPrincipal checker);

    /** Called when the request is rejected or withdrawn, to release what it held (e.g. a customer being opened). */
    default void rejected(JsonNode payload, String reason, boolean withdrawn) {
    }
}
