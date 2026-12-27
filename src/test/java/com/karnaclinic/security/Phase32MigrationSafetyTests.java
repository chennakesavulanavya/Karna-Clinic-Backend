package com.karnaclinic.security;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.Optional;

import org.junit.jupiter.api.Test;
import org.springframework.data.jpa.repository.Query;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.SimpleTransactionStatus;

import com.karnaclinic.entity.Appointment;
import com.karnaclinic.entity.MeetingStatus;
import com.karnaclinic.entity.NotificationDeliveryStatus;
import com.karnaclinic.repository.AppointmentRepository;
import com.karnaclinic.service.EmailService;
import com.karnaclinic.service.GoogleCalendarGateway;
import com.karnaclinic.service.GoogleOAuthService;
import com.karnaclinic.service.MeetingAccessService;
import com.karnaclinic.service.MeetingService;
import com.karnaclinic.service.WhatsAppService;

/**
 * Phase 3.2 static SQL migration safety tests and runtime notification-status guards
 * (zero database connections or SQL execution).
 */
class Phase32MigrationSafetyTests {

    private static final Path MIGRATION_DIR = Path.of("src/main/resources/db/migration");

    private String readMigration(String filename) throws Exception {
        return Files.readString(MIGRATION_DIR.resolve(filename));
    }

    private String uncommentedSql(String sql) {
        StringBuilder sb = new StringBuilder();
        for (String line : sql.split("\\R")) {
            String trimmed = line.trim();
            if (!trimmed.startsWith("--")) {
                sb.append(line).append('\n');
            }
        }
        return sb.toString();
    }

    @Test
    void v3DocumentsAmbiguityAndBothPoliciesWithoutAutoSelectingEither() throws Exception {
        String raw = readMigration("V3__independent_meeting_notifications.sql");
        String active = uncommentedSql(raw).toUpperCase();

        assertTrue(raw.contains("POLICY A"));
        assertTrue(raw.contains("POLICY B"));
        assertTrue(raw.contains("AMBIGUITY"));
        assertFalse(active.contains("UPDATE "), "V3 must not automatically execute a backfill UPDATE.");
    }

    @Test
    void v4SkipsHistoricalCompletedReadyRowsAndMatchesRepositoryQuery() throws Exception {
        String raw = readMigration("V4__bounded_meeting_notification_retries.sql");
        String active = uncommentedSql(raw);

        // Must backfill COMPLETED + READY + non-null meeting_link + unsent channels to SKIPPED.
        assertTrue(active.contains("status = 'COMPLETED'"));
        assertTrue(active.contains("meeting_status = 'READY'"));
        assertTrue(active.contains("meeting_link IS NOT NULL"));
        assertTrue(active.contains("email_notify_status = 'SKIPPED'"));
        assertTrue(active.contains("whatsapp_notify_status = 'SKIPPED'"));
        assertTrue(active.contains("email_notify_next_attempt_at = NULL"));
        assertTrue(active.contains("whatsapp_notify_next_attempt_at = NULL"));
        // Phase 3.2.1: Must include PENDING, FAILED, and IN_PROGRESS for both channels.
        assertTrue(active.contains("email_notify_status IN ('PENDING', 'FAILED', 'IN_PROGRESS')"));
        assertTrue(active.contains("whatsapp_notify_status IN ('PENDING', 'FAILED', 'IN_PROGRESS')"));
        // Must NOT mark BOOKED or IN_PROGRESS appointments SKIPPED.
        assertFalse(active.contains("status = 'BOOKED'"));
        assertFalse(active.contains("status = 'IN_PROGRESS'"));
        // Partial index matches repository exclusion.
        assertTrue(active.contains("status NOT IN ('CANCELLED', 'COMPLETED')"));

        Method repoMethod = AppointmentRepository.class.getMethod("findReadyWithUnsentNotifications", java.time.LocalDateTime.class);
        Query query = repoMethod.getAnnotation(Query.class);
        assertTrue(query.nativeQuery());
        assertTrue(query.value().contains("status NOT IN ('CANCELLED', 'COMPLETED')"));
    }

    @Test
    void v5VerifiesConstraintTableAndDefinitionWithoutAutoDroppingAndKeepsDuplicateChecks() throws Exception {
        String raw = readMigration("V5__payment_and_slot_integrity_constraints.sql");
        String active = uncommentedSql(raw);

        assertTrue(active.contains("conrelid = 'public.appointments'::regclass"));
        assertTrue(active.contains("c.convalidated"));
        assertTrue(active.contains("v_convalidated IS NOT TRUE"));
        assertTrue(active.contains("pg_get_constraintdef(c.oid)"));
        assertTrue(active.contains("v_shape_ok"));
        assertTrue(active.contains("^checkrazorpay_order_status=anyarray\\["));
        assertTrue(active.contains("^checkrazorpay_order_statusin("));
        assertTrue(active.contains("RAISE EXCEPTION"));
        assertTrue(active.contains("ARRAY['ambiguous', 'created', 'creating', 'none']"));
        assertFalse(active.toUpperCase().contains("DROP CONSTRAINT"));
        assertFalse(active.toUpperCase().contains("CONCURRENTLY"));
        // Duplicate-detection pre-checks preserved in header comments.
        assertTrue(raw.contains("GROUP BY doctor_id, appointment_date, slot"));
        assertTrue(raw.contains("GROUP BY razorpay_order_id"));
    }

    /**
     * Static Java simulation mirroring V5's normalization, anchored regex whitelist, and
     * sorted literal-set check. Does NOT replace live PostgreSQL runtime execution.
     */
    @Test
    void v5ConstraintMatcherAcceptsExactCanonicalFormsAndRejectsWeakerExpressions() {
        // Valid canonical PostgreSQL renderings (with and without casts / different ordering)
        assertTrue(matchesV5Constraint(
                "CHECK (((razorpay_order_status)::text = ANY ((ARRAY['NONE'::character varying, 'CREATING'::character varying, 'CREATED'::character varying, 'AMBIGUOUS'::character varying])::text[])))"));
        assertTrue(matchesV5Constraint(
                "CHECK (razorpay_order_status IN ('AMBIGUOUS', 'CREATED', 'CREATING', 'NONE'))"));
        assertTrue(matchesV5Constraint(
                "CHECK (razorpay_order_status = ANY (ARRAY['NONE'::varchar(32), 'CREATING'::varchar(32), 'CREATED'::varchar(32), 'AMBIGUOUS'::varchar(32)]))"));

        // Weaker, broader, or unexpected expressions MUST be rejected!
        assertFalse(matchesV5Constraint(
                "CHECK (razorpay_order_status IN ('NONE', 'CREATING', 'CREATED', 'AMBIGUOUS') OR true)"));
        assertFalse(matchesV5Constraint(
                "CHECK (razorpay_order_status IN ('NONE', 'CREATING', 'CREATED', 'AMBIGUOUS') OR status = 'BOOKED')"));
        assertFalse(matchesV5Constraint(
                "CHECK (razorpay_order_status IN ('NONE', 'CREATING', 'CREATED', 'AMBIGUOUS') AND payment_amount > 0)"));
        assertFalse(matchesV5Constraint(
                "CHECK (razorpay_order_status IS NULL OR razorpay_order_status IN ('NONE', 'CREATING', 'CREATED', 'AMBIGUOUS'))"));
        assertFalse(matchesV5Constraint(
                "CHECK (razorpay_order_status IN ('NONE', 'CREATING', 'CREATED', 'AMBIGUOUS', 'EXTRA'))"));
        assertFalse(matchesV5Constraint(
                "CHECK (razorpay_order_status IN ('NONE', 'CREATING', 'CREATED'))"));
        assertFalse(matchesV5Constraint(
                "CHECK (razorpay_order_status NOT IN ('NONE', 'CREATING', 'CREATED', 'AMBIGUOUS'))"));
        assertFalse(matchesV5Constraint(
                "CHECK (status IN ('NONE', 'CREATING', 'CREATED', 'AMBIGUOUS'))"));
        assertFalse(matchesV5Constraint(
                "CHECK (razorpay_order_status = ANY (ARRAY['NONE','CREATING','CREATED','AMBIGUOUS']) OR length(razorpay_order_status) > 0)"));
        assertFalse(matchesV5Constraint(
                "CHECK (razorpay_order_status = 'NONE' OR razorpay_order_status = 'CREATING' OR razorpay_order_status = 'CREATED' OR razorpay_order_status = 'AMBIGUOUS')"));
    }

    private boolean matchesV5Constraint(String condef) {
        String norm = condef.toLowerCase(java.util.Locale.ENGLISH);
        norm = norm.replaceAll("::(character\\s+varying(\\(\\d+\\))?|varchar(\\(\\d+\\))?|text(\\[\\])?)", "");
        norm = norm.replaceAll("\\s+", "");
        String flat = norm.replaceAll("[\\(\\)]", "");

        boolean shapeOk = norm.matches("^check\\(.*\\)$")
                && (flat.matches("^checkrazorpay_order_status=anyarray\\[('[a-z_]+',){3}'[a-z_]+'\\]$")
                        || flat.matches("^checkrazorpay_order_statusin('[a-z_]+',){3}'[a-z_]+'$"));
        if (!shapeOk) {
            return false;
        }
        java.util.List<String> vals = new java.util.ArrayList<>();
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("'([^']+)'").matcher(flat);
        while (m.find()) {
            vals.add(m.group(1));
        }
        java.util.Collections.sort(vals);
        return vals.equals(java.util.List.of("ambiguous", "created", "creating", "none"));
    }

    @Test
    void v6AndV7KeepExpectedForeignKeysAndRlsEnabledWithoutDrops() throws Exception {
        String v6 = uncommentedSql(readMigration("V6__appointment_reports.sql")).toUpperCase();
        String v7 = uncommentedSql(readMigration("V7__patient_report_otp_challenges.sql")).toUpperCase();

        assertTrue(v6.contains("ON DELETE RESTRICT"));
        assertTrue(v6.contains("ENABLE ROW LEVEL SECURITY"));
        assertFalse(v6.contains("DROP TABLE"));

        assertTrue(v7.contains("ON DELETE CASCADE"));
        assertTrue(v7.contains("ENABLE ROW LEVEL SECURITY"));
        assertFalse(v7.contains("DROP TABLE"));
    }

    @Test
    void meetingServiceSkipsCompletedAppointmentsWhileDispatchingBookedAndInProgress() {
        AppointmentRepository repo = mock(AppointmentRepository.class);
        lenient().when(repo.save(any())).thenAnswer(inv -> inv.getArgument(0));
        EmailService email = mock(EmailService.class);
        WhatsAppService wa = mock(WhatsAppService.class);
        MeetingAccessService access = new MeetingAccessService("meet-secret-phase-32-32-bytes-minimum-!");
        PlatformTransactionManager tx = mock(PlatformTransactionManager.class);
        lenient().when(tx.getTransaction(any())).thenReturn(new SimpleTransactionStatus());

        MeetingService svc = new MeetingService(
                repo, mock(GoogleOAuthService.class), mock(GoogleCalendarGateway.class),
                access, email, wa, tx);

        // 1) COMPLETED appointment with READY Meet link -> NEVER sends stale notifications
        Appointment completed = readyAppt(1L, "KC-32-DONE", "COMPLETED");
        when(repo.findByIdForUpdate(1L)).thenReturn(Optional.of(completed));
        svc.dispatchPendingNotificationsForAppointment(1L);
        verify(email, never()).sendMeetingLinkReadyTracked(any());
        verify(wa, never()).sendMeetingLinkReadyTracked(any());

        // 2) BOOKED appointment -> STILL dispatches normally
        Appointment booked = readyAppt(2L, "KC-32-BOOKED", "BOOKED");
        when(repo.findByIdForUpdate(2L)).thenReturn(Optional.of(booked));
        when(email.sendMeetingLinkReadyTracked(any())).thenReturn(true);
        when(wa.sendMeetingLinkReadyTracked(any())).thenReturn(true);
        svc.dispatchPendingNotificationsForAppointment(2L);
        verify(email).sendMeetingLinkReadyTracked(booked);
        verify(wa).sendMeetingLinkReadyTracked(booked);

        // 3) IN_PROGRESS appointment -> STILL dispatches normally
        Appointment inProgress = readyAppt(3L, "KC-32-PROG", "IN_PROGRESS");
        when(repo.findByIdForUpdate(3L)).thenReturn(Optional.of(inProgress));
        svc.dispatchPendingNotificationsForAppointment(3L);
        verify(email).sendMeetingLinkReadyTracked(inProgress);
        verify(wa).sendMeetingLinkReadyTracked(inProgress);
    }

    private Appointment readyAppt(Long id, String ref, String status) {
        return Appointment.builder()
                .id(id)
                .appointmentId(ref)
                .fullName("Test Patient")
                .email("patient@example.test")
                .phone("9876543210")
                .appointmentDate(LocalDate.of(2026, 12, 26))
                .slot("10:00 AM")
                .status(status)
                .meetingStatus(MeetingStatus.READY)
                .meetingLink("https://meet.google.com/abc-defg-hij")
                .emailMeetingLinkSent(false)
                .whatsappMeetingLinkSent(false)
                .emailNotifyStatus(NotificationDeliveryStatus.PENDING)
                .whatsappNotifyStatus(NotificationDeliveryStatus.PENDING)
                .emailNotifyAttempts(0)
                .whatsappNotifyAttempts(0)
                .build();
    }
}
