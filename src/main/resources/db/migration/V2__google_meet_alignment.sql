-- =============================================================================
-- Karna Clinic — Google Meet & Calendar Schema Alignment (Reference Script)
-- =============================================================================
-- IMPORTANT:
--   1. DO NOT run this script against production without explicit approval
--      and a verified Supabase database backup.
--   2. On live Supabase project (kiwuefpptlyotvtxolnl), these columns, table,
--      and partial indexes ALREADY exist (verified read-only). This script
--      is idempotent (IF NOT EXISTS) so fresh/staging environments match prod
--      without duplicating any existing columns or indexes.
-- =============================================================================

ALTER TABLE public.appointments
    ADD COLUMN IF NOT EXISTS meeting_provider VARCHAR(50),
    ADD COLUMN IF NOT EXISTS meeting_status VARCHAR(50),
    ADD COLUMN IF NOT EXISTS meeting_request_id VARCHAR(255),
    ADD COLUMN IF NOT EXISTS meeting_attempts INTEGER NOT NULL DEFAULT 0,
    ADD COLUMN IF NOT EXISTS meeting_next_attempt_at TIMESTAMP WITHOUT TIME ZONE,
    ADD COLUMN IF NOT EXISTS meeting_error_code VARCHAR(100),
    ADD COLUMN IF NOT EXISTS confirmation_sent BOOLEAN NOT NULL DEFAULT FALSE,
    ADD COLUMN IF NOT EXISTS meeting_link_sent BOOLEAN NOT NULL DEFAULT FALSE;

CREATE TABLE IF NOT EXISTS public.google_oauth_credentials (
    id BIGINT PRIMARY KEY,
    encrypted_refresh_token TEXT NOT NULL,
    scopes VARCHAR(500),
    status VARCHAR(50) NOT NULL,
    connected_at TIMESTAMP WITHOUT TIME ZONE,
    updated_at TIMESTAMP WITHOUT TIME ZONE,
    last_error VARCHAR(255)
);

CREATE UNIQUE INDEX IF NOT EXISTS ux_appointments_google_event_id
    ON public.appointments (google_event_id)
    WHERE google_event_id IS NOT NULL;

CREATE INDEX IF NOT EXISTS ix_appointments_meeting_work
    ON public.appointments (meeting_next_attempt_at)
    WHERE meeting_status IN ('PENDING', 'FAILED', 'CANCEL_PENDING');

ALTER TABLE public.google_oauth_credentials ENABLE ROW LEVEL SECURITY;
