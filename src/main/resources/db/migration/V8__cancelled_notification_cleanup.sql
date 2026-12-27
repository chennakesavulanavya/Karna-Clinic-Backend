-- =============================================================================
-- Karna Clinic — Terminal CANCELLED Notification Cleanup (V8, Forward-Only)
-- =============================================================================
-- Ticket: Phase 3.3D
--
-- IMPORTANT:
--   1. DO NOT execute against production or staging without explicit approval
--      and a verified database backup.
--   2. Forward-only script: does NOT modify V2, V3, V4, V5, V6, or V7.
--      Safe and idempotent on fresh databases, databases already at V4–V7, and
--      on repeated executions (subsequent runs match 0 rows).
--   3. Preconditions:
--        - Apply strictly AFTER V2, V3, and V4 (and after V5–V7 in standard order).
--        - Requires columns from V3 (email_meeting_link_sent,
--          whatsapp_meeting_link_sent) and V4 (email_notify_status,
--          email_notify_next_attempt_at, whatsapp_notify_status,
--          whatsapp_notify_next_attempt_at).
--   4. Execution method (matches V2–V7 manual migration convention):
--        Wrap explicitly in a single transaction block with ON_ERROR_STOP=1:
--          BEGIN;
--          -- execute both UPDATE statements below
--          COMMIT;
--        Row-level locks acquired by PostgreSQL serialize cleanly against
--        MeetingService's SELECT ... FOR UPDATE claims on CANCELLED rows and
--        do not lock active BOOKED or IN_PROGRESS appointments.
--   5. Preserved state:
--        - Preserves SENT, SKIPPED, and FAILED_PERMANENT notification states.
--        - Preserves any channel whose *_meeting_link_sent flag is TRUE.
--        - Preserves *_notify_attempts and *_notify_error_code for audit history.
--        - Leaves COMPLETED, BOOKED, and IN_PROGRESS appointments untouched.
--        - Introduces no schema changes, indexes, or constraints.
--   6. Rollback considerations:
--        Data-only cleanup. Restoring prior transient states (PENDING, FAILED,
--        IN_PROGRESS) and retry timestamps requires the pre-migration backup.
-- =============================================================================

UPDATE public.appointments
   SET email_notify_status = 'SKIPPED',
       email_notify_next_attempt_at = NULL
 WHERE status = 'CANCELLED'
   AND email_meeting_link_sent = FALSE
   AND email_notify_status IN ('PENDING', 'FAILED', 'IN_PROGRESS');

UPDATE public.appointments
   SET whatsapp_notify_status = 'SKIPPED',
       whatsapp_notify_next_attempt_at = NULL
 WHERE status = 'CANCELLED'
   AND whatsapp_meeting_link_sent = FALSE
   AND whatsapp_notify_status IN ('PENDING', 'FAILED', 'IN_PROGRESS');
