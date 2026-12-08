-- V73: company policy for fingerprint / face (passkey) sign-in. OPTIONAL (default): everyone chooses.
-- REQUIRED_ADMINS: HR and admin users must register at least one device; their password stays as a backup.
ALTER TABLE company ADD COLUMN IF NOT EXISTS passkey_sign_in_policy VARCHAR(20) NOT NULL DEFAULT 'OPTIONAL';
