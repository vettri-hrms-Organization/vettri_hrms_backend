-- V72: verified check-in. Employees register their phone once (a passkey: the phone's own fingerprint or face
-- unlock); a company can then require that verification on every web/mobile check-in. Only the public key is
-- stored: no fingerprint or face data ever reaches Vettri. Offices can also be limited to their own network.
-- Additive only.

CREATE TABLE IF NOT EXISTS employee_passkey (
    id               BIGSERIAL PRIMARY KEY,
    company_id       BIGINT       NOT NULL REFERENCES company(id),
    user_id          BIGINT       NOT NULL REFERENCES app_user(id),
    credential_id    VARCHAR(512) NOT NULL,
    user_handle      VARCHAR(128) NOT NULL,
    public_key_cose  TEXT         NOT NULL,
    sign_count       BIGINT       NOT NULL DEFAULT 0,
    device_label     VARCHAR(120),
    created_at       TIMESTAMP(6) WITHOUT TIME ZONE NOT NULL,
    last_used_at     TIMESTAMP(6) WITHOUT TIME ZONE,
    revoked_at       TIMESTAMP(6) WITHOUT TIME ZONE,
    CONSTRAINT uk_employee_passkey_credential UNIQUE (credential_id)
);
CREATE INDEX IF NOT EXISTS ix_employee_passkey_user ON employee_passkey (user_id);

-- LOCATION (today's behaviour) or PASSKEY (fingerprint/face on a registered phone + location).
ALTER TABLE company ADD COLUMN IF NOT EXISTS check_in_verification VARCHAR(20) NOT NULL DEFAULT 'LOCATION';

-- Optional: comma-separated public IPs or CIDR ranges of the office internet connection.
ALTER TABLE office_location ADD COLUMN IF NOT EXISTS allowed_networks VARCHAR(500);

-- How a check-in was verified, for audits (e.g. PASSKEY, PASSKEY+NETWORK).
ALTER TABLE attendance_session ADD COLUMN IF NOT EXISTS check_in_verification VARCHAR(40);
