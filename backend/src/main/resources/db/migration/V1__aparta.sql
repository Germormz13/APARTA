CREATE TABLE aparta_environment (
    singleton boolean PRIMARY KEY DEFAULT true CHECK (singleton),
    mode varchar(12) NOT NULL CHECK (mode IN ('disabled', 'local', 'pey'))
);

CREATE TABLE merchants (
    id uuid PRIMARY KEY,
    login varchar(120) NOT NULL UNIQUE,
    display_name varchar(120) NOT NULL,
    password_hash varchar(60) NOT NULL,
    bank_account varchar(64) UNIQUE,
    enabled boolean NOT NULL
);

CREATE TABLE orders (
    id uuid PRIMARY KEY,
    merchant_id uuid NOT NULL REFERENCES merchants(id),
    request_key uuid NOT NULL,
    description varchar(120) NOT NULL,
    total_cents bigint NOT NULL CHECK (total_cents BETWEEN 1 AND 100000000),
    advance_cents bigint NOT NULL CHECK (advance_cents > 0 AND advance_cents <= total_cents),
    status varchar(24) NOT NULL CHECK (status IN ('PENDIENTE_ANTICIPO', 'ANTICIPADO', 'LIQUIDADO', 'CANCELADO')),
    version integer NOT NULL DEFAULT 0 CHECK (version >= 0),
    created_at timestamptz NOT NULL DEFAULT current_timestamp,
    UNIQUE (merchant_id, request_key)
);
CREATE INDEX order_history ON orders (merchant_id, created_at DESC, id DESC);

CREATE TABLE payment_attempts (
    id uuid PRIMARY KEY,
    order_id uuid NOT NULL REFERENCES orders(id),
    request_key uuid NOT NULL,
    kind varchar(12) NOT NULL CHECK (kind IN ('ANTICIPO','SALDO')),
    amount_cents bigint NOT NULL CHECK (amount_cents BETWEEN 1 AND 100000000),
    status varchar(16) NOT NULL CHECK (status IN
        ('CREANDO','PENDIENTE','INCIERTO','CONFIRMADO','FALLIDO','EXPIRADO','REVISION')),
    provider varchar(12) NOT NULL CHECK (provider IN ('local','pey')),
    provider_ref varchar(90),
    bank_account varchar(64) NOT NULL,
    recipient_name varchar(120) NOT NULL,
    public_token_hash char(64) NOT NULL UNIQUE,
    qr_payload varchar(2048),
    review_required boolean NOT NULL DEFAULT false,
    pay_until timestamptz,
    created_at timestamptz NOT NULL DEFAULT current_timestamp,
    public_until timestamptz NOT NULL,
    UNIQUE (order_id, request_key),
    UNIQUE (provider, provider_ref)
);
CREATE UNIQUE INDEX one_open_payment_per_type ON payment_attempts (order_id, kind)
    WHERE status IN ('CREANDO','PENDIENTE','INCIERTO');
CREATE INDEX attempts_by_order ON payment_attempts (order_id, created_at DESC);

CREATE TABLE payment_credits (
    attempt_id uuid PRIMARY KEY REFERENCES payment_attempts(id),
    provider varchar(12) NOT NULL,
    transaction_ref varchar(90) NOT NULL,
    confirmed_at timestamptz NOT NULL,
    UNIQUE (provider, transaction_ref)
);
CREATE INDEX credits_by_date ON payment_credits (confirmed_at DESC);

CREATE TABLE payment_events (
    id uuid PRIMARY KEY,
    attempt_id uuid REFERENCES payment_attempts(id),
    source varchar(12) NOT NULL,
    external_key varchar(140) NOT NULL,
    provider_ref varchar(90),
    transaction_ref varchar(90),
    reported_cents bigint,
    paid_at timestamptz,
    body_hash char(64),
    outcome varchar(40) NOT NULL,
    received_at timestamptz NOT NULL DEFAULT current_timestamp,
    UNIQUE (source, external_key)
);
CREATE INDEX events_by_attempt ON payment_events (attempt_id, received_at);

CREATE TABLE audit_events (
    id uuid PRIMARY KEY,
    actor_id uuid REFERENCES merchants(id),
    order_id uuid REFERENCES orders(id),
    attempt_id uuid REFERENCES payment_attempts(id),
    action varchar(40) NOT NULL,
    from_state varchar(24),
    to_state varchar(24),
    reason varchar(40),
    correlation_id uuid NOT NULL,
    occurred_at timestamptz NOT NULL DEFAULT clock_timestamp()
);
CREATE INDEX audit_by_order ON audit_events (order_id, occurred_at, id);

CREATE FUNCTION prevent_history_changes() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    RAISE EXCEPTION 'El registro histórico es de solo inserción';
END;
$$;
CREATE TRIGGER immutable_credits BEFORE UPDATE OR DELETE ON payment_credits
    FOR EACH ROW EXECUTE FUNCTION prevent_history_changes();
CREATE TRIGGER immutable_events BEFORE UPDATE OR DELETE ON payment_events
    FOR EACH ROW EXECUTE FUNCTION prevent_history_changes();
CREATE TRIGGER immutable_audit BEFORE UPDATE OR DELETE ON audit_events
    FOR EACH ROW EXECUTE FUNCTION prevent_history_changes();
