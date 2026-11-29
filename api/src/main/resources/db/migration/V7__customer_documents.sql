-- KYC documents (ID scans, certificates of incorporation, proof of address...). The file is encrypted with the
-- installation's key (CORE_SECRET_KEY) before it is stored; its SHA-256 is of the original, to prove it unchanged.
-- Documents are never changed or removed: a better scan is added alongside.
CREATE TABLE customer_documents (
    id            uuid PRIMARY KEY,
    customer_id   uuid         NOT NULL REFERENCES customers (id),
    kind          varchar(30)  NOT NULL CHECK (kind IN ('NATIONAL_ID', 'PASSPORT', 'REFUGEE_ID', 'OWNER_ID',
                      'CERTIFICATE_OF_INCORPORATION', 'TAX_CERTIFICATE', 'PROOF_OF_ADDRESS', 'OTHER')),
    description   varchar(200),
    file_name     varchar(200) NOT NULL,
    content_type  varchar(40)  NOT NULL CHECK (content_type IN ('application/pdf', 'image/jpeg', 'image/png')),
    size_bytes    integer      NOT NULL CHECK (size_bytes > 0),
    sha256        char(64)     NOT NULL,
    content       bytea        NOT NULL,
    uploaded_by   uuid         NOT NULL REFERENCES staff (id),
    uploaded_at   timestamptz  NOT NULL DEFAULT now()
);
CREATE INDEX customer_documents_customer ON customer_documents (customer_id, uploaded_at DESC);
CREATE TRIGGER customer_documents_append_only BEFORE UPDATE OR DELETE ON customer_documents FOR EACH ROW EXECUTE FUNCTION forbid_change();

GRANT SELECT, INSERT ON customer_documents TO "${app_role}";
