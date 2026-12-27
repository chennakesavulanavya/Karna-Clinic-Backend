-- =============================================================================
-- Karna Clinic — Patient Report Email OTP Challenges (V7)
-- =============================================================================
-- Ticket: Phase 2.7.2 (Patient Identity Verification Before Report-Token Issuance)
--
-- IMPORTANT:
--   1. DO NOT execute against production without explicit client approval and a
--      verified Supabase database backup.
--   2. Apply strictly AFTER V2, V3, V4, V5, and V6. Do NOT modify earlier migrations.
--   3. Stores ONLY HMAC-SHA256 hashes of OTP codes and contact fingerprints.
--      NEVER stores plaintext OTP codes, raw email addresses, or phone numbers.
--   4. RLS enabled with ZERO anon/public policies (accessed strictly by backend).
-- =============================================================================

CREATE TABLE IF NOT EXISTS public.patient_report_otp_challenges (
    id                  BIGSERIAL PRIMARY KEY,
    appointment_id      BIGINT       NOT NULL,
    contact_fingerprint VARCHAR(64)  NOT NULL,
    otp_hash            VARCHAR(64)  NOT NULL,
    attempt_count       INTEGER      NOT NULL DEFAULT 0,
    max_attempts        INTEGER      NOT NULL DEFAULT 5,
    expires_at          TIMESTAMP WITHOUT TIME ZONE NOT NULL,
    consumed_at         TIMESTAMP WITHOUT TIME ZONE,
    last_sent_at        TIMESTAMP WITHOUT TIME ZONE NOT NULL,
    created_at          TIMESTAMP WITHOUT TIME ZONE NOT NULL DEFAULT (NOW() AT TIME ZONE 'UTC'),

    CONSTRAINT fk_report_otp_appointment
        FOREIGN KEY (appointment_id)
        REFERENCES public.appointments (id)
        ON DELETE CASCADE,
    CONSTRAINT chk_report_otp_attempts
        CHECK (attempt_count >= 0 AND max_attempts > 0 AND attempt_count <= max_attempts)
);

CREATE INDEX IF NOT EXISTS ix_report_otp_appointment_created
    ON public.patient_report_otp_challenges (appointment_id, created_at DESC);

CREATE INDEX IF NOT EXISTS ix_report_otp_active
    ON public.patient_report_otp_challenges (appointment_id, expires_at)
    WHERE consumed_at IS NULL;

ALTER TABLE public.patient_report_otp_challenges ENABLE ROW LEVEL SECURITY;

-- Rollback (only after rolling application code back to pre-Phase 2.7.2):
--   DROP TABLE IF EXISTS public.patient_report_otp_challenges;
