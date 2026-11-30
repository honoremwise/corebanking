-- Roles as data: each a named set of permissions. The built-in roles start with the permissions they always had;
-- administrators create roles and change any of them, with a second administrator's approval.

CREATE TABLE roles (
    code         varchar(40)  PRIMARY KEY CHECK (code ~ '^[A-Z][A-Z0-9_]{1,39}$'),
    name         varchar(80)  NOT NULL,
    description  varchar(300),
    built_in     boolean      NOT NULL DEFAULT false,
    active       boolean      NOT NULL DEFAULT true,
    created_at   timestamptz  NOT NULL DEFAULT now()
);
INSERT INTO roles (code, name, description, built_in) VALUES
    ('ADMIN', 'Administrator', 'Staff, roles and branches. Moves no money.', true),
    ('FINANCE', 'Finance', 'Chart of accounts, journals, products, charges, rates, limits, reports.', true),
    ('OPERATIONS', 'Operations', 'Close of business and the calendar.', true),
    ('AUDITOR', 'Internal audit', 'Reads everything, including the audit log; changes nothing.', true),
    ('COMPLIANCE', 'Compliance', 'KYC approval, restrictions, AML alerts and reviews.', true),
    ('CUSTOMER_SERVICE', 'Customer service', 'Customers, accounts, transfers, standing orders, cheques.', true),
    ('TELLER', 'Teller', 'Till, cash deposits and withdrawals.', true),
    ('HEAD_TELLER', 'Head teller', 'Vault cash; approves tills and large cash.', true),
    ('BRANCH_MANAGER', 'Branch manager', 'Approves account openings, large transfers, closures, reversals.', true),
    ('CREDIT_OFFICER', 'Credit officer', 'Loan applications and repayments, overdraft requests.', true),
    ('CREDIT_MANAGER', 'Credit manager', 'Approves loans and overdrafts; asks for write-offs.', true);

CREATE TABLE role_permissions (
    role_code   varchar(40)  NOT NULL REFERENCES roles (code),
    permission  varchar(80)  NOT NULL,
    PRIMARY KEY (role_code, permission)
);

-- Permissions already given to the built-in roles once (so a permission an administrator takes away stays away).
CREATE TABLE permission_seeds (
    permission  varchar(80)  PRIMARY KEY,
    seeded_at   timestamptz  NOT NULL DEFAULT now()
);

ALTER TABLE staff_roles ALTER COLUMN role TYPE varchar(40);
ALTER TABLE staff_roles ADD CONSTRAINT staff_roles_role FOREIGN KEY (role) REFERENCES roles (code);

GRANT SELECT, INSERT, UPDATE ON roles TO "${app_role}";
GRANT SELECT, INSERT, DELETE ON role_permissions TO "${app_role}";
GRANT SELECT, INSERT ON permission_seeds TO "${app_role}";
