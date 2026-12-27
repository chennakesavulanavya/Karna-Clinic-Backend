package com.karnaclinic.security;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.junit.jupiter.api.Test;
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
 * Phase 3.3D regression tests for forward-only {@code V8__cancelled_notification_cleanup.sql}.
 *
 * <p>Because {@code pom.xml} intentionally includes no embedded database (H2/Testcontainers),
 * live SQL execution and concurrent row-lock serialization of {@code V8} are validated directly
 * against disposable PostgreSQL 17.6 outside Maven. This suite validates:
 * <ol>
 *   <li>Exact parsed structure and predicate safety of {@code V8} (two independent channel
 *       {@code UPDATE} statements, no DDL, no modifications to attempt/error columns, no
 *       edits to {@code V2}–{@code V7}).</li>
 *   <li>Runtime {@link MeetingService} alignment for {@code CANCELLED}, {@code COMPLETED},
 *       {@code BOOKED}, and {@code IN_PROGRESS} appointments including independent email and
 *       WhatsApp transitions, timestamp clearing, and attempt/error-code preservation.</li>
 * </ol></p>
 */
class Phase33DCancelledNotificationCleanupTests {

    private static final Path MIGRATION_DIR = Path.of("src/main/resources/db/migration");
    private static final LocalDateTime STALE_TS = LocalDateTime.of(2026, 12, 25, 10, 0, 0);

    private String uncommentedSql(String sql) {
        StringBuilder sb = new StringBuilder();
        for (String line : sql.split("\\R")) {
            if (!line.trim().startsWith("--")) {
                sb.append(line).append('\n');
            }
        }
        return sb.toString();
    }

    private String normalizeSql(String sql) {
        return sql.replaceAll("\\s+", " ").trim();
    }

    @Test
    void v8ContainsOnlyTwoIndependentScopedUpdatesAndNoDdlOrAuditFieldChanges() throws Exception {
        String raw = Files.readString(MIGRATION_DIR.resolve("V8__cancelled_notification_cleanup.sql"));
        String active = uncommentedSql(raw);
        String upper = active.toUpperCase();

        // Must be pure data-only forward cleanup: no DDL or destructive statements.
        for (String forbidden : new String[] {
                "ALTER TABLE", "CREATE TABLE", "CREATE INDEX", "DROP ", "DELETE ",
                "INSERT ", "TRUNCATE ", "NOTIFY_ATTEMPTS", "NOTIFY_ERROR_CODE",
                "MEETING_LINK_SENT = TRUE", "SET EMAIL_MEETING_LINK_SENT",
                "SET WHATSAPP_MEETING_LINK_SENT", "STATUS = 'COMPLETED'",
                "STATUS = 'BOOKED'", "STATUS = 'IN_PROGRESS'" }) {
            assertFalse(upper.contains(forbidden), "V8 must not contain: " + forbidden);
        }

        // Split into SQL statements (expect exactly 2 non-empty UPDATE statements).
        String[] parts = active.split(";");
        int nonEmpty = 0;
        for (String part : parts) {
            if (!part.trim().isEmpty()) {
                nonEmpty++;
            }
        }
        assertEquals(2, nonEmpty, "V8 must execute exactly two independent UPDATE statements.");

        String expectedEmail = "UPDATE public.appointments SET email_notify_status = 'SKIPPED', "
                + "email_notify_next_attempt_at = NULL WHERE status = 'CANCELLED' "
                + "AND email_meeting_link_sent = FALSE "
                + "AND email_notify_status IN ('PENDING', 'FAILED', 'IN_PROGRESS')";

        String expectedWhatsApp = "UPDATE public.appointments SET whatsapp_notify_status = 'SKIPPED', "
                + "whatsapp_notify_next_attempt_at = NULL WHERE status = 'CANCELLED' "
                + "AND whatsapp_meeting_link_sent = FALSE "
                + "AND whatsapp_notify_status IN ('PENDING', 'FAILED', 'IN_PROGRESS')";

        assertEquals(expectedEmail, normalizeSql(parts[0]));
        assertEquals(expectedWhatsApp, normalizeSql(parts[1]));
    }

    @Test
    void v8DocumentsPreconditionsTransactionExecutionAndIdempotencyAndLeavesV4Unchanged() throws Exception {
        String v8Raw = Files.readString(MIGRATION_DIR.resolve("V8__cancelled_notification_cleanup.sql"));
        assertTrue(v8Raw.contains("BEGIN;"));
        assertTrue(v8Raw.contains("COMMIT;"));
        assertTrue(v8Raw.contains("ON_ERROR_STOP=1"));
        assertTrue(v8Raw.toLowerCase().contains("idempotent"));
        assertTrue(v8Raw.contains("V2, V3, and V4"));

        // Confirm V4 retains its original CANCELLED = 'PENDING' filter (untouched forward-only strategy).
        String v4Active = uncommentedSql(Files.readString(MIGRATION_DIR.resolve("V4__bounded_meeting_notification_retries.sql")));
        Matcher m = Pattern.compile("WHERE\\s+status\\s*=\\s*'CANCELLED'[^;]+;", Pattern.CASE_INSENSITIVE)
                .matcher(v4Active);
        int cancelledBlocks = 0;
        while (m.find()) {
            cancelledBlocks++;
            assertTrue(m.group().contains("= 'PENDING'"),
                    "V4's original CANCELLED block must remain unmodified under forward-only V8 strategy.");
            assertFalse(m.group().contains("IN ('PENDING', 'FAILED', 'IN_PROGRESS')"),
                    "V4 must not be edited in place under Option B.");
        }
        assertEquals(2, cancelledBlocks);
    }

    @Test
    void scheduleCancellationTransitionsUnsentNonTerminalChannelsIndependentlyAndPreservesSentAndMetadata() {
        MeetingService svc = createMeetingService(mock(AppointmentRepository.class),
                mock(EmailService.class), mock(WhatsAppService.class));

        // 1) CANCELLED + PENDING / FAILED / IN_PROGRESS -> SKIPPED, timestamps cleared, attempts & error codes preserved.
        for (String initial : new String[] {
                NotificationDeliveryStatus.PENDING,
                NotificationDeliveryStatus.FAILED,
                NotificationDeliveryStatus.IN_PROGRESS }) {
            Appointment a = appt(1L, "CANCELLED", false, initial, 2, STALE_TS, "EMAIL_PROVIDER_REJECTED",
                    false, initial, 3, STALE_TS, "WHATSAPP_SEND_EXCEPTION");
            svc.scheduleCancellation(a);
            assertEquals(NotificationDeliveryStatus.SKIPPED, a.getEmailNotifyStatus());
            assertNull(a.getEmailNotifyNextAttemptAt());
            assertEquals(2, a.getEmailNotifyAttempts());
            assertEquals("EMAIL_PROVIDER_REJECTED", a.getEmailNotifyErrorCode());
            assertEquals(NotificationDeliveryStatus.SKIPPED, a.getWhatsappNotifyStatus());
            assertNull(a.getWhatsappNotifyNextAttemptAt());
            assertEquals(3, a.getWhatsappNotifyAttempts());
            assertEquals("WHATSAPP_SEND_EXCEPTION", a.getWhatsappNotifyErrorCode());
            assertNull(a.getMeetingLink());
        }

        // 2) Independent channels: email SENT protected while WhatsApp FAILED transitions to SKIPPED.
        Appointment mixed = appt(2L, "CANCELLED",
                true, NotificationDeliveryStatus.SENT, 1, null, null,
                false, NotificationDeliveryStatus.FAILED, 2, STALE_TS, "WHATSAPP_PROVIDER_REJECTED");
        svc.scheduleCancellation(mixed);
        assertTrue(Boolean.TRUE.equals(mixed.getEmailMeetingLinkSent()));
        assertEquals(NotificationDeliveryStatus.SENT, mixed.getEmailNotifyStatus());
        assertEquals(1, mixed.getEmailNotifyAttempts());
        assertFalse(Boolean.TRUE.equals(mixed.getWhatsappMeetingLinkSent()));
        assertEquals(NotificationDeliveryStatus.SKIPPED, mixed.getWhatsappNotifyStatus());
        assertNull(mixed.getWhatsappNotifyNextAttemptAt());
        assertEquals(2, mixed.getWhatsappNotifyAttempts());
        assertEquals("WHATSAPP_PROVIDER_REJECTED", mixed.getWhatsappNotifyErrorCode());

        // 3) TRUE sent flag protects channel even if status string were stale PENDING.
        Appointment sentProtected = appt(3L, "CANCELLED",
                true, NotificationDeliveryStatus.PENDING, 1, STALE_TS, null,
                false, NotificationDeliveryStatus.PENDING, 0, STALE_TS, null);
        svc.scheduleCancellation(sentProtected);
        assertEquals(NotificationDeliveryStatus.PENDING, sentProtected.getEmailNotifyStatus());
        assertNotNull(sentProtected.getEmailNotifyNextAttemptAt());
        assertEquals(NotificationDeliveryStatus.SKIPPED, sentProtected.getWhatsappNotifyStatus());
        assertNull(sentProtected.getWhatsappNotifyNextAttemptAt());
    }

    @Test
    void dispatchSkipsCancelledAndCompletedWhileLeavingBookedAndInProgressActive() {
        AppointmentRepository repo = mock(AppointmentRepository.class);
        lenient().when(repo.save(any())).thenAnswer(inv -> inv.getArgument(0));
        EmailService email = mock(EmailService.class);
        WhatsAppService wa = mock(WhatsAppService.class);
        when(email.sendMeetingLinkReadyTracked(any())).thenReturn(true);
        when(wa.sendMeetingLinkReadyTracked(any())).thenReturn(true);

        MeetingService svc = createMeetingService(repo, email, wa);

        Appointment cancelled = appt(10L, "CANCELLED",
                false, NotificationDeliveryStatus.SKIPPED, 1, null, null,
                false, NotificationDeliveryStatus.FAILED_PERMANENT, 5, null, "WHATSAPP_EXHAUSTED");
        when(repo.findByIdForUpdate(10L)).thenReturn(Optional.of(cancelled));
        svc.dispatchPendingNotificationsForAppointment(10L);
        assertEquals(NotificationDeliveryStatus.SKIPPED, cancelled.getEmailNotifyStatus());
        assertEquals(NotificationDeliveryStatus.FAILED_PERMANENT, cancelled.getWhatsappNotifyStatus());

        Appointment completed = appt(11L, "COMPLETED",
                false, NotificationDeliveryStatus.PENDING, 0, STALE_TS, null,
                false, NotificationDeliveryStatus.IN_PROGRESS, 1, STALE_TS, null);
        when(repo.findByIdForUpdate(11L)).thenReturn(Optional.of(completed));
        svc.dispatchPendingNotificationsForAppointment(11L);
        assertEquals(NotificationDeliveryStatus.PENDING, completed.getEmailNotifyStatus());
        assertEquals(NotificationDeliveryStatus.IN_PROGRESS, completed.getWhatsappNotifyStatus());

        verify(email, never()).sendMeetingLinkReadyTracked(cancelled);
        verify(wa, never()).sendMeetingLinkReadyTracked(cancelled);
        verify(email, never()).sendMeetingLinkReadyTracked(completed);
        verify(wa, never()).sendMeetingLinkReadyTracked(completed);

        Appointment booked = appt(12L, "BOOKED",
                false, NotificationDeliveryStatus.PENDING, 0, null, null,
                false, NotificationDeliveryStatus.PENDING, 0, null, null);
        when(repo.findByIdForUpdate(12L)).thenReturn(Optional.of(booked));
        svc.dispatchPendingNotificationsForAppointment(12L);
        assertEquals(NotificationDeliveryStatus.SENT, booked.getEmailNotifyStatus());
        assertEquals(NotificationDeliveryStatus.SENT, booked.getWhatsappNotifyStatus());

        Appointment inProg = appt(13L, "IN_PROGRESS",
                false, NotificationDeliveryStatus.PENDING, 0, null, null,
                false, NotificationDeliveryStatus.PENDING, 0, null, null);
        when(repo.findByIdForUpdate(13L)).thenReturn(Optional.of(inProg));
        svc.dispatchPendingNotificationsForAppointment(13L);
        assertEquals(NotificationDeliveryStatus.SENT, inProg.getEmailNotifyStatus());
        assertEquals(NotificationDeliveryStatus.SENT, inProg.getWhatsappNotifyStatus());
    }

    private MeetingService createMeetingService(
            AppointmentRepository repo, EmailService email, WhatsAppService wa) {
        PlatformTransactionManager tx = mock(PlatformTransactionManager.class);
        lenient().when(tx.getTransaction(any())).thenReturn(new SimpleTransactionStatus());
        return new MeetingService(
                repo,
                mock(GoogleOAuthService.class),
                mock(GoogleCalendarGateway.class),
                new MeetingAccessService("meet-secret-phase-33d-32-bytes-minimum-!"),
                email,
                wa,
                tx);
    }

    private Appointment appt(
            Long id, String status,
            boolean eSent, String eStatus, int eAttempts, LocalDateTime eNext, String eErr,
            boolean wSent, String wStatus, int wAttempts, LocalDateTime wNext, String wErr) {
        return Appointment.builder()
                .id(id)
                .appointmentId("KC-33D-" + id)
                .fullName("Synthetic Patient")
                .email("patient@example.test")
                .phone("9876543210")
                .appointmentDate(LocalDate.of(2026, 12, 26))
                .slot("10:00 AM")
                .status(status)
                .meetingStatus(MeetingStatus.READY)
                .meetingLink("https://meet.google.com/abc-defg-hij")
                .emailMeetingLinkSent(eSent)
                .emailNotifyStatus(eStatus)
                .emailNotifyAttempts(eAttempts)
                .emailNotifyNextAttemptAt(eNext)
                .emailNotifyErrorCode(eErr)
                .whatsappMeetingLinkSent(wSent)
                .whatsappNotifyStatus(wStatus)
                .whatsappNotifyAttempts(wAttempts)
                .whatsappNotifyNextAttemptAt(wNext)
                .whatsappNotifyErrorCode(wErr)
                .build();
    }
}
