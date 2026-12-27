-- =============================================================================
-- Karna Clinic — Admin Role & is_admin Flag Consistency Guard (V11, Forward-Only)
-- =============================================================================
-- Ticket: Phase 3.5.14 (P3513-MED-03, Correction A)
--
-- IMPORTANT:
--   1. Forward-only migration: apply strictly after V1–V10. Does NOT modify V1–V10.
--   2. Does NOT hardcode any doctor ID, email, or mutable full_name.
--   3. Does NOT promote, demote, or mutate any existing doctor row.
--   4. Aborts safely with RAISE EXCEPTION listing ONLY affected numeric doctor IDs
--      (no names, emails, or personal data) if any inconsistency exists:
--        - More than one row with is_admin = TRUE
--        - Any row with is_admin = TRUE and COALESCE(role, '') <> 'ADMIN'
--        - Any row with COALESCE(is_admin, FALSE) = FALSE and COALESCE(role, '') = 'ADMIN'
--   5. Adds CHECK constraint chk_doctors_admin_role_consistency enforcing:
--        COALESCE(is_admin, FALSE) = (COALESCE(role, '') = 'ADMIN')
--   6. Wrap explicitly in BEGIN; ... COMMIT; with ON_ERROR_STOP=1.
-- =============================================================================

DO $$
DECLARE
    v_dup_admin_ids         TEXT;
    v_flag_without_role_ids TEXT;
    v_role_without_flag_ids TEXT;
    v_constraint_exists     BOOLEAN;
BEGIN
    SELECT CASE WHEN COUNT(*) > 1
                THEN string_agg(id::TEXT, ', ' ORDER BY id)
                ELSE NULL
           END
      INTO v_dup_admin_ids
      FROM public.doctors
     WHERE is_admin = TRUE;

    IF v_dup_admin_ids IS NOT NULL THEN
        RAISE EXCEPTION
            'V11 aborted: multiple doctor rows have is_admin = TRUE. Affected doctor ID(s): [%]. Resolve manually before rerunning V11.',
            v_dup_admin_ids;
    END IF;

    SELECT string_agg(id::TEXT, ', ' ORDER BY id)
      INTO v_flag_without_role_ids
      FROM public.doctors
     WHERE COALESCE(is_admin, FALSE) = TRUE
       AND COALESCE(role, '') <> 'ADMIN';

    IF v_flag_without_role_ids IS NOT NULL THEN
        RAISE EXCEPTION
            'V11 aborted: doctor row(s) have is_admin = TRUE without role = ADMIN. Affected doctor ID(s): [%]. Resolve manually before rerunning V11.',
            v_flag_without_role_ids;
    END IF;

    SELECT string_agg(id::TEXT, ', ' ORDER BY id)
      INTO v_role_without_flag_ids
      FROM public.doctors
     WHERE COALESCE(is_admin, FALSE) = FALSE
       AND COALESCE(role, '') = 'ADMIN';

    IF v_role_without_flag_ids IS NOT NULL THEN
        RAISE EXCEPTION
            'V11 aborted: doctor row(s) have role = ADMIN with is_admin <> TRUE. Affected doctor ID(s): [%]. Resolve manually before rerunning V11.',
            v_role_without_flag_ids;
    END IF;

    SELECT EXISTS (
        SELECT 1
          FROM pg_constraint
         WHERE conrelid = 'public.doctors'::regclass
           AND conname = 'chk_doctors_admin_role_consistency'
    )
      INTO v_constraint_exists;

    IF NOT v_constraint_exists THEN
        ALTER TABLE public.doctors
            ADD CONSTRAINT chk_doctors_admin_role_consistency
            CHECK (
                COALESCE(is_admin, FALSE) =
                (COALESCE(role, '') = 'ADMIN')
            );
    END IF;
END $$;
