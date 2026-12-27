-- =============================================================================
-- Karna Clinic — Normalized Private Medical Reports Metadata Table (V6)
-- =============================================================================
-- Ticket: P23-HIGH-01 & P23-MED-06 (Phase 2.7)
--
-- IMPORTANT:
--   1. DO NOT execute against production without explicit client approval and a
--      verified Supabase database backup.
--   2. Migration order: apply strictly AFTER V2, V3, V4, and V5.
--      Do NOT modify V2, V3, V4, or V5.
--   3. Stores ONLY immutable metadata and private Supabase Storage object keys.
--      NEVER store signed URLs in this table — signed URLs are generated on
--      demand with a 300-second expiry after strict authorization checks.
--   4. ON DELETE RESTRICT prevents accidental automatic deletion of medical
--      reports when removing appointments. Any deletion or retention change
--      requires an explicit clinic-approved process.
--   5. Existing legacy filenames inside public.appointments.medical_reports
--      are NOT automatically fabricated into Storage object keys. See
--      KARNA_CLINIC_PHASE_2_7_MIGRATION_AND_CUTOVER_PLAN.md for the read-only
--      audit query and safe backfill procedure.
-- =============================================================================

CREATE TABLE IF NOT EXISTS public.appointment_reports (
    id                  BIGSERIAL PRIMARY KEY,
    report_id           VARCHAR(64)  NOT NULL,
    appointment_id      BIGINT       NOT NULL,
    storage_bucket      VARCHAR(100) NOT NULL,
    object_key          VARCHAR(512) NOT NULL,
    display_filename    VARCHAR(255) NOT NULL,
    content_type        VARCHAR(100) NOT NULL,
    byte_size           BIGINT       NOT NULL,
    sha256_checksum     VARCHAR(64),
    uploaded_by_role    VARCHAR(32)  NOT NULL,
    uploaded_by_subject VARCHAR(255) NOT NULL,
    status              VARCHAR(32)  NOT NULL DEFAULT 'ACTIVE',
    created_at          TIMESTAMP WITHOUT TIME ZONE NOT NULL DEFAULT (NOW() AT TIME ZONE 'UTC'),

    CONSTRAINT ux_appointment_reports_report_id
        UNIQUE (report_id),
    CONSTRAINT ux_appointment_reports_object_key
        UNIQUE (object_key),
    CONSTRAINT fk_appointment_reports_appointment
        FOREIGN KEY (appointment_id)
        REFERENCES public.appointments (id)
        ON DELETE RESTRICT,
    CONSTRAINT chk_appointment_reports_byte_size
        CHECK (byte_size > 0 AND byte_size <= 10485760),
    CONSTRAINT chk_appointment_reports_content_type
        CHECK (content_type IN ('application/pdf', 'image/jpeg', 'image/png', 'image/webp')),
    CONSTRAINT chk_appointment_reports_uploaded_by_role
        CHECK (uploaded_by_role IN ('PATIENT', 'DOCTOR', 'ADMIN')),
    CONSTRAINT chk_appointment_reports_status
        CHECK (status IN ('ACTIVE', 'ARCHIVED'))
);

CREATE INDEX IF NOT EXISTS ix_appointment_reports_appointment_status
    ON public.appointment_reports (appointment_id, status, created_at);

CREATE INDEX IF NOT EXISTS ix_appointment_reports_created_at
    ON public.appointment_reports (created_at DESC);

-- Match existing Supabase posture: RLS enabled with ZERO anon/public policies.
-- Only the Spring Boot backend (direct Postgres role) reads/writes this table.
ALTER TABLE public.appointment_reports ENABLE ROW LEVEL SECURITY;

-- =============================================================================
-- Read-only legacy audit query (run manually BEFORE cutover; no PII returned):
--
--   SELECT COUNT(*) AS appointments_with_legacy_reports
--     FROM public.appointments
--    WHERE medical_reports IS NOT NULL
--      AND btrim(medical_reports) <> '';
--
-- Rollback (ONLY after rolling application code back to pre-Phase 2.7 AND
-- confirming no unbacked patient report metadata exists):
--   -- Do NOT drop automatically if clinical records have been written.
--   -- DROP TABLE IF EXISTS public.appointment_reports;
-- =============================================================================
