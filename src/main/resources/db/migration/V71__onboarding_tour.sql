-- V71: first-run guidance. tour_completed_at records when a person finished (or dismissed) the in-app product tour,
-- so it is shown once per person rather than once per browser. company.onboarding_choice (V70) records the admin's
-- answer to the first-login welcome popup.
--
-- Backfill: companies and people that already exist are treated as onboarded, so current customers do not suddenly
-- get a welcome popup or an automatic tour. They can still start the tour from the account menu.

ALTER TABLE app_user ADD COLUMN IF NOT EXISTS tour_completed_at TIMESTAMP(6) WITHOUT TIME ZONE;

UPDATE company SET onboarding_choice = 'EXISTING' WHERE onboarding_choice IS NULL;
UPDATE app_user SET tour_completed_at = CURRENT_TIMESTAMP WHERE tour_completed_at IS NULL AND last_login_at IS NOT NULL;
