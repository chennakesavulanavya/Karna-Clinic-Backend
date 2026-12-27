-- =============================================================================
-- Karna Clinic — Payment Order Concurrency & Slot Integrity Constraints
-- =============================================================================
-- Ticket: P25-HIGH-01, P25-HIGH-02 & P26R-MED-02 (Phase 2.6A / 2.6A.1)
--
-- IMPORTANT:
--   1. DO NOT execute against production without explicit client approval and a
--      verified Supabase database backup.
--   2. Safe & idempotent where possible. Apply strictly AFTER V2, V3, and V4,
--      and BEFORE deploying the Phase 2.6A / 2.6A.1 backend build.
--   3. BEFORE creating unique indexes, run BOTH duplicate audit queries below on
--      production (do NOT assume historical data is clean):
--        SELECT doctor_id, appointment_date, slot, COUNT(*)
--          FROM public.appointments
--         WHERE status IN ('BOOKED', 'IN_PROGRESS', 'COMPLETED')
--         GROUP BY doctor_id, appointment_date, slot
--        HAVING COUNT(*) > 1;
--
--        SELECT razorpay_order_id, COUNT(*)
--          FROM public.appointments
--         WHERE razorpay_order_id IS NOT NULL
--         GROUP BY razorpay_order_id
--        HAVING COUNT(*) > 1;
--
--   4. Atomic Execution Procedures (Phase 2.7.4):
--      OPTION A — Staging / small tables (atomic single transaction):
--        Run BOTH duplicate-audit queries above first (both MUST return 0 rows).
--        Then wrap ALTER TABLE + UPDATE + CHECK + standard CREATE UNIQUE INDEX
--        inside a single BEGIN; ... COMMIT; block so any failure rolls back
--        cleanly without leaving half-applied schema state:
--          BEGIN;
--          -- execute all statements below in this file (no CONCURRENTLY!)
--          COMMIT;
--        IMPORTANT: NEVER execute CREATE INDEX CONCURRENTLY inside a
--        BEGIN ... COMMIT block (PostgreSQL rejects it with ERROR 25001).
--
--      OPTION B — Large live production table (zero-downtime write availability):
--        Step 1 (in a transaction): run ALTER TABLE + UPDATE + CHECK, then COMMIT.
--        Step 2 (OUTSIDE any transaction block / autocommit ON): run each
--        unique index separately with CREATE UNIQUE INDEX CONCURRENTLY:
--          CREATE UNIQUE INDEX CONCURRENTLY IF NOT EXISTS ux_appointments_razorpay_order_id
--              ON public.appointments (razorpay_order_id)
--              WHERE razorpay_order_id IS NOT NULL;
--          CREATE UNIQUE INDEX CONCURRENTLY IF NOT EXISTS ux_appointments_doctor_date_slot_active
--              ON public.appointments (doctor_id, appointment_date, slot)
--              WHERE status IN ('BOOKED', 'IN_PROGRESS', 'COMPLETED');
--        If a CONCURRENTLY build fails, drop the INVALID index before retrying.
--
-- Rollback considerations:
--   Only drop these indexes/constraints/columns after rolling application code
--   back to a pre-Phase 2.6A build:
--     DROP INDEX IF EXISTS public.ux_appointments_doctor_date_slot_active;
--     DROP INDEX IF EXISTS public.ux_appointments_razorpay_order_id;
--     ALTER TABLE public.appointments
--         DROP CONSTRAINT IF EXISTS chk_appointments_razorpay_order_status,
--         DROP COLUMN IF EXISTS razorpay_order_status,
--         DROP COLUMN IF EXISTS razorpay_order_lease_until;
-- =============================================================================

ALTER TABLE public.appointments
    ADD COLUMN IF NOT EXISTS razorpay_order_status VARCHAR(32) NOT NULL DEFAULT 'NONE',
    ADD COLUMN IF NOT EXISTS razorpay_order_lease_until TIMESTAMP WITHOUT TIME ZONE;

-- Backfill existing appointments that already hold a Razorpay order ID.
UPDATE public.appointments
   SET razorpay_order_status = 'CREATED',
       razorpay_order_lease_until = NULL
 WHERE razorpay_order_id IS NOT NULL
   AND razorpay_order_status = 'NONE';

-- Enforce allowed Razorpay order-creation states at the database layer (Phase 3.2 / 3.2.1).
-- Scopes strictly to public.appointments and verifies BOTH:
--   1. The constraint is a validated CHECK constraint (contype = 'c', convalidated = true).
--   2. The FULL normalized expression matches the exact allowed-set shape (anchored ^...$)
--      with NO extra OR / AND / IS NULL / NOT clauses and the exact sorted literal set
--      ARRAY['ambiguous', 'created', 'creating', 'none'].
-- Fails clearly without dropping or replacing if a same-named mismatched constraint exists.
-- Note: Runtime validation against live PostgreSQL remains pending (no local psql available).
DO $$
DECLARE
    v_contype      CHAR;
    v_convalidated BOOLEAN;
    v_condef       TEXT;
    v_norm         TEXT;
    v_flat         TEXT;
    v_shape_ok     BOOLEAN;
    v_vals         TEXT[];
BEGIN
    SELECT c.contype, c.convalidated, pg_get_constraintdef(c.oid)
      INTO v_contype, v_convalidated, v_condef
      FROM pg_constraint c
     WHERE c.conrelid = 'public.appointments'::regclass
       AND c.conname  = 'chk_appointments_razorpay_order_status';

    IF NOT FOUND THEN
        ALTER TABLE public.appointments
            ADD CONSTRAINT chk_appointments_razorpay_order_status
            CHECK (razorpay_order_status IN ('NONE', 'CREATING', 'CREATED', 'AMBIGUOUS'));
    ELSE
        -- Normalize lowercase, strip PostgreSQL type casts and whitespace, flatten grouping parens.
        v_norm := lower(v_condef);
        v_norm := regexp_replace(v_norm, '::(character\s+varying(\(\d+\))?|varchar(\(\d+\))?|text(\[\])?)', '', 'g');
        v_norm := regexp_replace(v_norm, '\s+', '', 'g');
        v_flat := regexp_replace(v_norm, '[\(\)]', '', 'g');

        -- Exact anchored full-expression whitelist rejects extra OR, AND, IS NULL, NOT,
        -- additional literals, or unrelated column predicates.
        v_shape_ok := v_norm ~ '^check\(.*\)$'
            AND (
                v_flat ~ '^checkrazorpay_order_status=anyarray\[(''[a-z_]+'',){3}''[a-z_]+''\]$'
                OR v_flat ~ '^checkrazorpay_order_statusin(''[a-z_]+'',){3}''[a-z_]+''$'
            );

        SELECT array_agg(m[1] ORDER BY m[1])
          INTO v_vals
          FROM regexp_matches(v_flat, '''([^'']+)''', 'g') AS m;

        IF v_contype <> 'c'
           OR v_convalidated IS NOT TRUE
           OR v_shape_ok IS NOT TRUE
           OR v_vals IS DISTINCT FROM ARRAY['ambiguous', 'created', 'creating', 'none'] THEN
            RAISE EXCEPTION
                'Constraint chk_appointments_razorpay_order_status on public.appointments exists with unexpected or unvalidated definition (convalidated=%): %. Manual operator inspection required; migration aborted without dropping or replacing the constraint.',
                v_convalidated,
                v_condef;
        END IF;
    END IF;
END $$;

-- Guarantee one Razorpay order ID can never be attached to multiple appointments.
CREATE UNIQUE INDEX IF NOT EXISTS ux_appointments_razorpay_order_id
    ON public.appointments (razorpay_order_id)
    WHERE razorpay_order_id IS NOT NULL;

-- Defense-in-depth database uniqueness for active doctor/date/slot reservations.
-- Paired with Doctor-row PESSIMISTIC_WRITE locking in AppointmentService & MeetingService.
CREATE UNIQUE INDEX IF NOT EXISTS ux_appointments_doctor_date_slot_active
    ON public.appointments (doctor_id, appointment_date, slot)
    WHERE status IN ('BOOKED', 'IN_PROGRESS', 'COMPLETED');
