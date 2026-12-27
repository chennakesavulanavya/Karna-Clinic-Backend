-- =============================================================================
-- Karna Clinic — Durable Single-Use Google OAuth Pending States (V13)
-- =============================================================================
-- Ticket: Phase 3.5.44 (P3543-MED-04)
--
-- IMPORTANT:
--   1. PREPARED FOR REVIEW ONLY — DO NOT execute against staging or production
--      without explicit owner approval and a verified database backup.
--   2. Forward-only, idempotent migration. Does NOT modify V1-V12, historical
--      appointments, doctors, or existing google_oauth_credentials rows.
--   3. Stores ONLY the SHA-256 hex digest of the cryptographically random nonce
--      (never raw nonces, OAuth codes, refresh tokens, or secrets).
--   4. Enables Row Level Security (RLS) with ZERO anon/public policies so only
--      the backend database role can manage pending OAuth states.
--   5. Atomic single-use consumption is performed via conditional DELETE:
--        DELETE FROM public.google_oauth_pending_states
--         WHERE nonce_hash = :nonceHash
--           AND admin_principal = :adminPrincipal
--           AND purpose = :purpose
--           AND expires_at > :nowUtc;
--      Across multiple JVM instances or restarts, at most ONE request deletes
--      a row and proceeds.
-- =============================================================================

CREATE TABLE IF NOT EXISTS public.google_oauth_pending_states (
    nonce_hash VARCHAR(64) PRIMARY KEY,
    admin_principal VARCHAR(255) NOT NULL,
    purpose VARCHAR(50) NOT NULL,
    expires_at TIMESTAMP WITHOUT TIME ZONE NOT NULL,
    created_at TIMESTAMP WITHOUT TIME ZONE NOT NULL
);

CREATE INDEX IF NOT EXISTS ix_google_oauth_pending_states_expires_at
    ON public.google_oauth_pending_states (expires_at);

ALTER TABLE public.google_oauth_pending_states ENABLE ROW LEVEL SECURITY;

-- =============================================================================
-- ROLLBACK REFERENCE (only if V13 must be reverted before production use):
--   DROP TABLE IF EXISTS public.google_oauth_pending_states;
-- =============================================================================
