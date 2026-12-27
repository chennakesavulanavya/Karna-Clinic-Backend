-- =============================================================================
-- Karna Clinic — Reassignment Per-Channel Notification Tracking & Snapshots
-- (V12, Forward-Only)
-- =============================================================================
-- Ticket: Phase 3.5.14 (P3513-MED-04, P3513-LOW-02, Correction C)
--
-- IMPORTANT:
--   1. Forward-only migration: apply strictly after V1–V11. Does NOT modify V1–V10.
--   2. Preserves all existing appointment_reassignments rows safely:
--        - New per-channel columns default to 'NOT_APPLICABLE'.
--        - New doctor name snapshot columns are nullable so legacy rows stay valid.
--   3. Per-channel status contract:
--        'NOT_APPLICABLE' | 'PENDING' | 'SENT' | 'FAILED' | 'SKIPPED'
--   4. Aggregate status derivation (patient_notify_status / doctor_notify_status):
--        - Both channels NOT_APPLICABLE or SKIPPED            -> 'SKIPPED'
--        - All attempted channels SENT (zero FAILED)         -> 'SENT'
--        - Some SENT and some FAILED                         -> 'PARTIAL_FAILURE'
--        - All attempted channels FAILED (zero SENT)         -> 'FAILED'
--      A channel is never marked SENT merely because a call was initiated.
--   5. Wrap explicitly in BEGIN; ... COMMIT; with ON_ERROR_STOP=1.
-- =============================================================================

ALTER TABLE public.appointment_reassignments
    ADD COLUMN IF NOT EXISTS patient_email_notify_status    VARCHAR(32) NOT NULL DEFAULT 'NOT_APPLICABLE',
    ADD COLUMN IF NOT EXISTS patient_whatsapp_notify_status VARCHAR(32) NOT NULL DEFAULT 'NOT_APPLICABLE',
    ADD COLUMN IF NOT EXISTS doctor_email_notify_status     VARCHAR(32) NOT NULL DEFAULT 'NOT_APPLICABLE',
    ADD COLUMN IF NOT EXISTS doctor_whatsapp_notify_status  VARCHAR(32) NOT NULL DEFAULT 'NOT_APPLICABLE',
    ADD COLUMN IF NOT EXISTS previous_doctor_name           VARCHAR(255),
    ADD COLUMN IF NOT EXISTS new_doctor_name                VARCHAR(255);

-- Expand aggregate status CHECK constraints to include PARTIAL_FAILURE.
ALTER TABLE public.appointment_reassignments
    DROP CONSTRAINT IF EXISTS chk_appt_reassign_patient_notify,
    DROP CONSTRAINT IF EXISTS chk_appt_reassign_doctor_notify;

ALTER TABLE public.appointment_reassignments
    ADD CONSTRAINT chk_appt_reassign_patient_notify
        CHECK (patient_notify_status IN ('PENDING', 'SENT', 'PARTIAL_FAILURE', 'FAILED', 'SKIPPED')),
    ADD CONSTRAINT chk_appt_reassign_doctor_notify
        CHECK (doctor_notify_status IN ('PENDING', 'SENT', 'PARTIAL_FAILURE', 'FAILED', 'SKIPPED'));

-- Add CHECK constraints for all four per-channel columns (idempotent drop+add on new names).
ALTER TABLE public.appointment_reassignments
    DROP CONSTRAINT IF EXISTS chk_appt_reassign_patient_email_notify,
    DROP CONSTRAINT IF EXISTS chk_appt_reassign_patient_whatsapp_notify,
    DROP CONSTRAINT IF EXISTS chk_appt_reassign_doctor_email_notify,
    DROP CONSTRAINT IF EXISTS chk_appt_reassign_doctor_whatsapp_notify;

ALTER TABLE public.appointment_reassignments
    ADD CONSTRAINT chk_appt_reassign_patient_email_notify
        CHECK (patient_email_notify_status IN ('NOT_APPLICABLE', 'PENDING', 'SENT', 'FAILED', 'SKIPPED')),
    ADD CONSTRAINT chk_appt_reassign_patient_whatsapp_notify
        CHECK (patient_whatsapp_notify_status IN ('NOT_APPLICABLE', 'PENDING', 'SENT', 'FAILED', 'SKIPPED')),
    ADD CONSTRAINT chk_appt_reassign_doctor_email_notify
        CHECK (doctor_email_notify_status IN ('NOT_APPLICABLE', 'PENDING', 'SENT', 'FAILED', 'SKIPPED')),
    ADD CONSTRAINT chk_appt_reassign_doctor_whatsapp_notify
        CHECK (doctor_whatsapp_notify_status IN ('NOT_APPLICABLE', 'PENDING', 'SENT', 'FAILED', 'SKIPPED'));
