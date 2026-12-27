-- =============================================================================
-- Karna Clinic — Single Designated Admin Doctor Guard (V9, Forward-Only)
-- =============================================================================
-- Ticket: Phase 3.5.12 (Decision A: exactly one designated admin doctor)
--
-- IMPORTANT:
--   1. DO NOT execute against staging or production without explicit approval,
--      a verified database backup, and a read-only check confirming the exact
--      immutable doctors.id and verified email of the designated admin doctor.
--   2. Forward-only migration: does NOT modify V1–V8 and does NOT hardcode any
--      doctor ID, email, or mutable full_name.
--   3. Does NOT promote, demote, or alter any existing doctor row.
--   4. Aborts safely with RAISE EXCEPTION if more than one row currently has
--      is_admin = TRUE, requiring explicit operator resolution first.
--   5. Wrap explicitly in BEGIN; ... COMMIT; with ON_ERROR_STOP=1.
-- =============================================================================

DO $$
DECLARE
    v_admin_count       INTEGER;
    v_role_mismatch_cnt INTEGER;
BEGIN
    SELECT COUNT(*)
      INTO v_admin_count
      FROM public.doctors
     WHERE is_admin = TRUE;

    IF v_admin_count > 1 THEN
        RAISE EXCEPTION
            'V9 aborted: found % doctor rows with is_admin = TRUE (expected at most 1). Resolve duplicate admin flags manually without relying on full_name before rerunning V9.',
            v_admin_count;
    END IF;

    SELECT COUNT(*)
      INTO v_role_mismatch_cnt
      FROM public.doctors
     WHERE role = 'ADMIN'
       AND COALESCE(is_admin, FALSE) = FALSE;

    IF v_role_mismatch_cnt > 0 THEN
        RAISE NOTICE
            'V9 notice: found % doctor row(s) with role = ADMIN and is_admin <> TRUE. Review manually before enabling strict BearerTokenAuthFilter alignment.',
            v_role_mismatch_cnt;
    END IF;
END $$;

CREATE UNIQUE INDEX IF NOT EXISTS ux_doctors_single_admin
    ON public.doctors (is_admin)
    WHERE is_admin = TRUE;
