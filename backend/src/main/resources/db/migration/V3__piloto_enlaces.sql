ALTER TABLE payment_attempts
    ADD COLUMN provider_key_id varchar(26),
    ADD COLUMN checkout_url varchar(512),
    ADD COLUMN requested_cents bigint,
    ADD COLUMN poll_after timestamptz DEFAULT current_timestamp,
    ADD COLUMN read_failures integer NOT NULL DEFAULT 0;

CREATE INDEX link_poll_due ON payment_attempts (poll_after)
    WHERE provider='pey' AND status IN ('CREANDO','PENDIENTE','INCIERTO');

CREATE TABLE payment_link_notifications (
    message_id varchar(128) PRIMARY KEY,
    body_hash char(64) NOT NULL,
    attempt_id uuid NOT NULL,
    link_ref varchar(26) NOT NULL,
    expected_transaction varchar(26),
    consistent boolean NOT NULL,
    received_at timestamptz NOT NULL DEFAULT current_timestamp,
    next_read timestamptz DEFAULT current_timestamp,
    failures integer NOT NULL DEFAULT 0,
    outcome varchar(24) NOT NULL DEFAULT 'RECIBIDO'
);
CREATE INDEX link_notification_due ON payment_link_notifications(next_read) WHERE next_read IS NOT NULL;
