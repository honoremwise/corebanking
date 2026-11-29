package rw.corebanking.security;

/**
 * What a member of staff may do. Duties are split so that no single role can both change who has access and move
 * money: administrators manage staff and branches; finance keeps the chart of accounts and manual journals.
 */
public enum Role {
    /** Staff, roles and branches. Cannot post or approve money movements. */
    ADMIN,
    /** Chart of accounts, manual journals and their approval (by another finance officer), reports. */
    FINANCE,
    /** Opens and closes business days (end of day). */
    OPERATIONS,
    /** Reads everything, including the audit log; changes nothing. */
    AUDITOR,
    /** Approves new customers (KYC), reviews high-risk customers; AML alerts in later phases. */
    COMPLIANCE,
    /** Opens customers (their KYC goes to compliance for approval); accounts in the next phase. */
    CUSTOMER_SERVICE,
    TELLER,
    HEAD_TELLER,
    BRANCH_MANAGER,
    CREDIT_OFFICER,
    CREDIT_MANAGER
}
