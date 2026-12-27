-- =============================================================================
-- Karna Clinic — Bounded Meeting-Link Notification Retries (Reference Script)
-- =============================================================================
-- Ticket: P23-HIGH-04 (Phase 2.4C)
--
-- IMPORTANT:
--   1. DO NOT execute against production without explicit client approval and a
--      verified Supabase database backup.
--   2. Safe & idempotent (ADD COLUMN IF NOT EXISTS / CREATE INDEX IF NOT EXISTS).
--   3. Apply strictly AFTER V2__google_meet_alignment.sql and
--      V3__independent_meeting_notifications.sql. Do NOT edit V3 in place.
--
-- Purpose:
--   Adds independent status, attempt counter, next-attempt/lease timestamp, and
--   sanitized error code columns for Brevo email and Meta WhatsApp Cloud API so
--   meeting-link notifications use bounded exponential backoff, recover safely
--   across restarts, prevent duplicate concurrent sends, and stop retrying once
--   terminal states (SENT, SKIPPED, FAILED_PERMANENT) are reached.
--
-- Rollback considerations:
--   Dropping these columns is safe only after rolling back application code to
--   the pre-Phase 2.4C build (which does not map them). Retain backups if you
--   need to audit historical delivery attempts or error codes:
--     DROP INDEX IF EXISTS public.ix_appointments_meeting_notifications_due;
--     ALTER TABLE public.appointments
--         DROP COLUMN IF EXISTS email_notify_status,
--         DROP COLUMN IF EXISTS email_notify_attempts,
--         DROP COLUMN IF EXISTS email_notify_next_attempt_at,
--         DROP COLUMN IF EXISTS email_notify_error_code,
--         DROP COLUMN IF EXISTS whatsapp_notify_status,
--         DROP COLUMN IF EXISTS whatsapp_notify_attempts,
--         DROP COLUMN IF EXISTS whatsapp_notify_next_attempt_at,
--         DROP COLUMN IF EXISTS whatsapp_notify_error_code;
-- =============================================================================

ALTER TABLE public.appointments
    ADD COLUMN IF NOT EXISTS email_notify_status VARCHAR(32) NOT NULL DEFAULT 'PENDING',
    ADD COLUMN IF NOT EXISTS email_notify_attempts INTEGER NOT NULL DEFAULT 0,
    ADD COLUMN IF NOT EXISTS email_notify_next_attempt_at TIMESTAMP WITHOUT TIME ZONE,
    ADD COLUMN IF NOT EXISTS email_notify_error_code VARCHAR(100),
    ADD COLUMN IF NOT EXISTS whatsapp_notify_status VARCHAR(32) NOT NULL DEFAULT 'PENDING',
    ADD COLUMN IF NOT EXISTS whatsapp_notify_attempts INTEGER NOT NULL DEFAULT 0,
    ADD COLUMN IF NOT EXISTS whatsapp_notify_next_attempt_at TIMESTAMP WITHOUT TIME ZONE,
    ADD COLUMN IF NOT EXISTS whatsapp_notify_error_code VARCHAR(100);

-- Backfill historically delivered rows so they are never re-sent after rollout.
UPDATE public.appointments
   SET email_notify_status = 'SENT',
       email_notify_next_attempt_at = NULL
 WHERE email_meeting_link_sent = TRUE
   AND email_notify_status = 'PENDING';

UPDATE public.appointments
   SET whatsapp_notify_status = 'SENT',
       whatsapp_notify_next_attempt_at = NULL
 WHERE whatsapp_meeting_link_sent = TRUE
   AND whatsapp_notify_status = 'PENDING';

-- Mark unsent rows on already-cancelled appointments as SKIPPED so they never fire.
UPDATE public.appointments
   SET email_notify_status = 'SKIPPED',
       email_notify_next_attempt_at = NULL
 WHERE status = 'CANCELLED'
   AND email_meeting_link_sent = FALSE
   AND email_notify_status = 'PENDING';

UPDATE public.appointments
   SET whatsapp_notify_status = 'SKIPPED',
       whatsapp_notify_next_attempt_at = NULL
 WHERE status = 'CANCELLED'
   AND whatsapp_meeting_link_sent = FALSE
   AND whatsapp_notify_status = 'PENDING';

-- Mark unsent rows on already-completed historical appointments as SKIPPED so
-- MeetingRetryScheduler never sends stale Google Meet links after rollout (Phase 3.2 / 3.2.1).
-- Includes PENDING, FAILED, and IN_PROGRESS so stale worker leases on completed rows are
-- also cleared. Does NOT affect active BOOKED or IN_PROGRESS appointments.
UPDATE public.appointments
   SET email_notify_status = 'SKIPPED',
       email_notify_next_attempt_at = NULL
 WHERE status = 'COMPLETED'
   AND meeting_status = 'READY'
   AND meeting_link IS NOT NULL
   AND email_meeting_link_sent = FALSE
   AND email_notify_status IN ('PENDING', 'FAILED', 'IN_PROGRESS');

UPDATE public.appointments
   SET whatsapp_notify_status = 'SKIPPED',
       whatsapp_notify_next_attempt_at = NULL
 WHERE status = 'COMPLETED'
   AND meeting_status = 'READY'
   AND meeting_link IS NOT NULL
   AND whatsapp_meeting_link_sent = FALSE
   AND whatsapp_notify_status IN ('PENDING', 'FAILED', 'IN_PROGRESS');

-- Partial index matching AppointmentRepository.findReadyWithUnsentNotifications(now).
CREATE INDEX IF NOT EXISTS ix_appointments_meeting_notifications_due
    ON public.appointments (id)
    WHERE meeting_status = 'READY'
      AND meeting_link IS NOT NULL
      AND status NOT IN ('CANCELLED', 'COMPLETED')
      AND (
          (email_meeting_link_sent = FALSE
              AND email_notify_status IN ('PENDING', 'FAILED', 'IN_PROGRESS'))
          OR
          (whatsapp_meeting_link_sent = FALSE
              AND whatsapp_notify_status IN ('PENDING', 'FAILED', 'IN_PROGRESS'))
      );
