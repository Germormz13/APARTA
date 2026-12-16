ALTER TABLE merchants ADD COLUMN origin varchar(8) NOT NULL DEFAULT 'CONFIG'
    CHECK (origin IN ('CONFIG', 'SELF'));
ALTER TABLE merchants ALTER COLUMN password_hash TYPE varchar(255);

CREATE TABLE account_profiles (
    merchant_id uuid PRIMARY KEY REFERENCES merchants(id),
    email_ciphertext text NOT NULL,
    email_key char(64) NOT NULL UNIQUE,
    email_verified_at timestamptz NOT NULL,
    notice_version varchar(40) NOT NULL,
    consented_at timestamptz NOT NULL,
    epoch bigint NOT NULL DEFAULT 0 CHECK (epoch >= 0),
    bank_block_until timestamptz,
    recovery_until timestamptz
);

CREATE TABLE account_signups (
    id uuid PRIMARY KEY,
    login varchar(32) NOT NULL UNIQUE,
    display_name varchar(120) NOT NULL,
    email_ciphertext text NOT NULL,
    email_key char(64) NOT NULL UNIQUE,
    email_verified_at timestamptz,
    notice_version varchar(40) NOT NULL,
    consented_at timestamptz NOT NULL,
    expires_at timestamptz NOT NULL
);
CREATE INDEX account_signups_expiry ON account_signups (expires_at);

CREATE TABLE account_passkeys (
    credential_id varchar(1400) PRIMARY KEY,
    merchant_id uuid NOT NULL REFERENCES account_profiles(merchant_id),
    public_key text NOT NULL,
    counter bigint NOT NULL CHECK (counter >= 0),
    backup_eligible boolean NOT NULL,
    backed_up boolean NOT NULL,
    created_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    last_used_at timestamptz,
    revoked_at timestamptz
);
CREATE INDEX account_passkeys_owner ON account_passkeys (merchant_id);

CREATE TABLE account_recovery_codes (
    merchant_id uuid NOT NULL REFERENCES account_profiles(merchant_id),
    digest char(64) NOT NULL,
    PRIMARY KEY (merchant_id, digest)
);

CREATE TABLE account_email_proofs (
    flow_id uuid NOT NULL,
    purpose varchar(24) NOT NULL,
    recipient_key char(64) NOT NULL,
    digest char(64),
    attempts smallint NOT NULL DEFAULT 0 CHECK (attempts BETWEEN 0 AND 5),
    sends smallint NOT NULL DEFAULT 0 CHECK (sends BETWEEN 0 AND 3),
    window_start timestamptz NOT NULL,
    sent_at timestamptz,
    expires_at timestamptz,
    verified_at timestamptz,
    PRIMARY KEY (flow_id, purpose)
);
CREATE TABLE account_mail_limits (
    recipient_key char(64) PRIMARY KEY,
    window_start timestamptz NOT NULL,
    sends smallint NOT NULL CHECK (sends BETWEEN 0 AND 3)
);
CREATE TABLE account_mail_ip_limits (
    subject_key char(64) PRIMARY KEY,
    window_start timestamptz NOT NULL,
    sends smallint NOT NULL CHECK (sends BETWEEN 1 AND 20)
);
CREATE TABLE account_auth_limits (
    subject_key char(64) PRIMARY KEY,
    window_start timestamptz NOT NULL,
    attempts smallint NOT NULL DEFAULT 0 CHECK (attempts BETWEEN 0 AND 30),
    next_attempt_at timestamptz
);

CREATE TABLE account_outbox (
    id uuid PRIMARY KEY,
    flow_id uuid NOT NULL,
    purpose varchar(40) NOT NULL,
    recipient_ciphertext text,
    code_ciphertext text,
    attempts smallint NOT NULL DEFAULT 0 CHECK (attempts BETWEEN 0 AND 5),
    next_attempt_at timestamptz NOT NULL,
    expires_at timestamptz NOT NULL,
    status varchar(12) NOT NULL DEFAULT 'PENDING' CHECK (status IN ('PENDING','DELIVERED','EXPIRED','FAILED')),
    created_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    CHECK ((status='PENDING')=(recipient_ciphertext IS NOT NULL))
);
CREATE INDEX account_outbox_due ON account_outbox (next_attempt_at) WHERE status='PENDING';

CREATE TABLE account_changes (
    id uuid PRIMARY KEY,
    request_key uuid NOT NULL,
    merchant_id uuid NOT NULL REFERENCES account_profiles(merchant_id),
    kind varchar(24) NOT NULL CHECK (kind IN ('USERNAME','NAME','EMAIL','PASSWORD','FACTOR_ADD','FACTOR_REMOVE','CODES')),
    session_key char(64) NOT NULL,
    candidate text,
    epoch bigint NOT NULL,
    notice_version varchar(40),
    created_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    expires_at timestamptz NOT NULL,
    UNIQUE (merchant_id, kind),
    UNIQUE (merchant_id, request_key)
);
CREATE INDEX account_changes_owner ON account_changes (merchant_id);

CREATE TABLE account_recovery_requests (
    id uuid PRIMARY KEY,
    merchant_id uuid REFERENCES account_profiles(merchant_id),
    kind varchar(24) NOT NULL CHECK (kind IN ('PASSWORD','FACTOR','REVIEW')),
    epoch bigint,
    expires_at timestamptz NOT NULL,
    status varchar(12) NOT NULL CHECK (status IN ('PENDING','VERIFIED','COMPLETE','REVIEW'))
);

CREATE TABLE account_events (
    id uuid PRIMARY KEY,
    subject_id uuid NOT NULL,
    actor_id uuid,
    case_id uuid,
    action varchar(40) NOT NULL,
    from_state varchar(24),
    to_state varchar(24),
    reason varchar(40),
    version bigint,
    correlation_id uuid NOT NULL,
    occurred_at timestamptz NOT NULL DEFAULT clock_timestamp()
);
CREATE INDEX account_events_subject ON account_events (subject_id, occurred_at DESC, id);
CREATE TRIGGER immutable_account_events BEFORE UPDATE OR DELETE ON account_events
    FOR EACH ROW EXECUTE FUNCTION prevent_history_changes();
CREATE TRIGGER immutable_account_events_truncate BEFORE TRUNCATE ON account_events
    FOR EACH STATEMENT EXECUTE FUNCTION prevent_history_changes();

CREATE TABLE bank_reviewers (
    merchant_id uuid PRIMARY KEY REFERENCES account_profiles(merchant_id),
    duty varchar(10) NOT NULL CHECK (duty IN ('REVIEW','APPROVE','SUPPORT')),
    enabled boolean NOT NULL DEFAULT true
);

CREATE TABLE bank_receivers (
    id uuid PRIMARY KEY,
    merchant_id uuid NOT NULL REFERENCES account_profiles(merchant_id),
    request_key uuid NOT NULL,
    version bigint GENERATED ALWAYS AS IDENTITY UNIQUE,
    epoch bigint NOT NULL,
    state varchar(14) NOT NULL CHECK (state IN ('PENDING','REVIEW','UNCERTAIN','WAITING','ACTIVE',
        'REPLACED','CANCELLED','EXPIRED','REJECTED','SUSPENDED')),
    proposed_mac char(64),
    bank_fingerprint char(64) NOT NULL,
    bank_code char(3) NOT NULL CHECK (bank_code ~ '^[0-9]{3}$'),
    entity varchar(8) NOT NULL CHECK (entity IN ('PERSON','BUSINESS')),
    last_four char(4) NOT NULL CHECK (last_four ~ '^[0-9]{4}$'),
    holder_label varchar(120),
    session_key char(64) NOT NULL,
    notice_version varchar(40) NOT NULL,
    consented_at timestamptz NOT NULL,
    reference varchar(64) UNIQUE,
    decision_reason varchar(40),
    codi_active boolean NOT NULL DEFAULT false,
    submitted_key uuid,
    reviewer_id uuid REFERENCES bank_reviewers(merchant_id),
    approver_id uuid REFERENCES bank_reviewers(merchant_id),
    ownership_verified_at timestamptz,
    evidence_id uuid,
    approved_at timestamptz,
    eligible_at timestamptz,
    expires_at timestamptz NOT NULL,
    UNIQUE (merchant_id,request_key),
    CHECK (reviewer_id IS NULL OR reviewer_id <> merchant_id),
    CHECK (approver_id IS NULL OR approver_id <> merchant_id),
    CHECK (reviewer_id IS NULL OR approver_id IS NULL OR reviewer_id <> approver_id)
);
CREATE UNIQUE INDEX one_bank_candidate ON bank_receivers (merchant_id)
    WHERE state IN ('PENDING','REVIEW','UNCERTAIN','WAITING');
CREATE UNIQUE INDEX one_active_bank ON bank_receivers (merchant_id) WHERE state = 'ACTIVE';
CREATE UNIQUE INDEX one_active_or_candidate_bank_fingerprint ON bank_receivers (bank_fingerprint)
    WHERE state IN ('PENDING','REVIEW','UNCERTAIN','WAITING','ACTIVE');

CREATE TABLE bank_ownership_fixtures (
    id uuid PRIMARY KEY,
    receiver_id uuid NOT NULL REFERENCES bank_receivers(id),
    reference varchar(64) NOT NULL REFERENCES bank_receivers(reference),
    issued_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    claimed_at timestamptz,
    UNIQUE (receiver_id,reference)
);

CREATE TABLE receiver_incidents (
    id uuid PRIMARY KEY,
    receiver_id uuid NOT NULL REFERENCES bank_receivers(id),
    reporter_id uuid NOT NULL REFERENCES bank_reviewers(merchant_id),
    approver_id uuid NOT NULL REFERENCES bank_reviewers(merchant_id),
    state varchar(12) NOT NULL CHECK (state IN ('PENDING','PAUSED','REJECTED')),
    created_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    CHECK (reporter_id<>approver_id)
);
CREATE UNIQUE INDEX one_unresolved_receiver_incident ON receiver_incidents (receiver_id) WHERE state='PENDING';
