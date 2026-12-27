package com.karnaclinic.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.SimpleTransactionStatus;

import com.karnaclinic.entity.Appointment;
import com.karnaclinic.entity.MeetingStatus;
import com.karnaclinic.entity.NotificationDeliveryStatus;
import com.karnaclinic.repository.AppointmentRepository;

/**
 * Phase 2.4C regression tests for P23-HIGH-04: bounded exponential backoff,
 * independent email/WhatsApp retry state, lease-based concurrency safety,
 * restart recovery, terminal delivery states, and valid-meeting-link gating.
 *
 * <p>Uses isolated synthetic fixtures and a deterministic mutable {@link Clock} —
 * zero network calls, zero live database, zero {@code Thread.sleep} flakiness.</p>
 */
@ExtendWith(MockitoExtension.class)
class Phase24CNotificationReliabilityTests {

    private static final String TEST_HMAC_SECRET = "phase24c-test-hmac-secret-not-for-prod-456";
    private static final String VALID_MEET_URL = "https://meet.google.com/abc-defg-hij";

    private static final class MutableClock extends Clock {
        private final AtomicReference<Instant> current;
        private final ZoneId zone;

        MutableClock(Instant initial) {
            this.current = new AtomicReference<>(initial);
            this.zone = ZoneOffset.UTC;
        }

        void advance(Duration duration) {
            current.updateAndGet(t -> t.plus(duration));
        }

        @Override
        public ZoneId getZone() {
            return zone;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return current.get();
        }
    }

    @Mock
    private AppointmentRepository appointmentRepository;
    @Mock
    private GoogleOAuthService googleOAuthService;
    @Mock
    private GoogleCalendarGateway calendarGateway;
    @Mock
    private EmailService emailService;
    @Mock
    private WhatsAppService whatsAppService;

    private MutableClock clock;
    private MeetingAccessService meetingAccessService;
    private MeetingService meetingService;

    @BeforeEach
    void setUp() {
        clock = new MutableClock(Instant.parse("2026-12-24T05:00:00Z"));
        PlatformTransactionManager txManager = mock(PlatformTransactionManager.class);
        lenient().when(txManager.getTransaction(any())).thenReturn(new SimpleTransactionStatus());
        meetingAccessService = new MeetingAccessService(TEST_HMAC_SECRET);
        meetingService = new MeetingService(
                appointmentRepository,
                googleOAuthService,
                calendarGateway,
                meetingAccessService,
                emailService,
                whatsAppService,
                txManager,
                clock);
    }

    private Appointment readyAppointment(Long id) {
        return Appointment.builder()
                .id(id)
                .appointmentId("KC-24C-" + id)
                .fullName("Synthetic Patient")
                .phone("9000000044")
                .email("patient@example.test")
                .doctorId(9L)
                .doctorName("Dr. Test")
                .specialization("General")
                .appointmentDate(LocalDate.of(2027, 3, 1))
                .slot("11:00 AM")
                .status("BOOKED")
                .paymentStatus("SUCCESS")
                .meetingProvider(MeetingStatus.PROVIDER_GOOGLE_MEET)
                .meetingStatus(MeetingStatus.READY)
                .googleEventId("evt-24c-" + id)
                .meetingLink(VALID_MEET_URL)
                .meetingAttempts(1)
                .emailMeetingLinkSent(false)
                .emailNotifyStatus(NotificationDeliveryStatus.PENDING)
                .emailNotifyAttempts(0)
                .whatsappMeetingLinkSent(false)
                .whatsappNotifyStatus(NotificationDeliveryStatus.PENDING)
                .whatsappNotifyAttempts(0)
                .meetingLinkSent(false)
                .build();
    }

    private LocalDateTime clockUtc() {
        return LocalDateTime.ofInstant(clock.instant(), ZoneOffset.UTC);
    }

    private void stubRepositoryFor(Appointment appt) {
        when(appointmentRepository.findByIdForUpdate(appt.getId())).thenReturn(Optional.of(appt));
        when(appointmentRepository.save(any(Appointment.class))).thenAnswer(inv -> inv.getArgument(0));
    }

    private void stubReadOnlyFor(Appointment appt) {
        when(appointmentRepository.findByIdForUpdate(appt.getId())).thenReturn(Optional.of(appt));
    }

    // 1. Email success + 2. WhatsApp success + 12. No duplicate after success
    @Test
    void bothChannelsSucceed_markedSentAndNeverRepeated() {
        Appointment appt = readyAppointment(1L);
        stubRepositoryFor(appt);
        when(emailService.sendMeetingLinkReadyTracked(any())).thenReturn(true);
        when(whatsAppService.sendMeetingLinkReadyTracked(any())).thenReturn(true);

        Appointment after = meetingService.dispatchPendingNotificationsForAppointment(1L);

        assertTrue(Boolean.TRUE.equals(after.getEmailMeetingLinkSent()));
        assertEquals(NotificationDeliveryStatus.SENT, after.getEmailNotifyStatus());
        assertEquals(1, after.getEmailNotifyAttempts());
        assertNull(after.getEmailNotifyNextAttemptAt());
        assertNull(after.getEmailNotifyErrorCode());

        assertTrue(Boolean.TRUE.equals(after.getWhatsappMeetingLinkSent()));
        assertEquals(NotificationDeliveryStatus.SENT, after.getWhatsappNotifyStatus());
        assertEquals(1, after.getWhatsappNotifyAttempts());
        assertNull(after.getWhatsappNotifyNextAttemptAt());
        assertNull(after.getWhatsappNotifyErrorCode());

        assertTrue(Boolean.TRUE.equals(after.getMeetingLinkSent()));

        // Re-running must never resend either channel.
        meetingService.dispatchPendingNotificationsForAppointment(1L);
        verify(emailService, times(1)).sendMeetingLinkReadyTracked(any());
        verify(whatsAppService, times(1)).sendMeetingLinkReadyTracked(any());
    }

    // 3. Email failure while WhatsApp succeeds (meeting stays READY!)
    @Test
    void emailFailureWhileWhatsappSucceeds_tracksIndependentlyAndKeepsMeetingReady() {
        Appointment appt = readyAppointment(2L);
        stubRepositoryFor(appt);
        when(emailService.sendMeetingLinkReadyTracked(any())).thenReturn(false);
        when(whatsAppService.sendMeetingLinkReadyTracked(any())).thenReturn(true);

        Appointment after = meetingService.dispatchPendingNotificationsForAppointment(2L);

        assertEquals(MeetingStatus.READY, after.getMeetingStatus());
        assertEquals(VALID_MEET_URL, after.getMeetingLink());
        assertEquals("evt-24c-2", after.getGoogleEventId());

        assertFalse(Boolean.TRUE.equals(after.getEmailMeetingLinkSent()));
        assertEquals(NotificationDeliveryStatus.FAILED, after.getEmailNotifyStatus());
        assertEquals(1, after.getEmailNotifyAttempts());
        assertEquals(clockUtc().plusMinutes(1), after.getEmailNotifyNextAttemptAt());
        assertEquals("EMAIL_PROVIDER_REJECTED", after.getEmailNotifyErrorCode());

        assertTrue(Boolean.TRUE.equals(after.getWhatsappMeetingLinkSent()));
        assertEquals(NotificationDeliveryStatus.SENT, after.getWhatsappNotifyStatus());
        assertNull(after.getWhatsappNotifyNextAttemptAt());
        assertFalse(Boolean.TRUE.equals(after.getMeetingLinkSent()));
    }

    // 4. WhatsApp failure while email succeeds + 5. Retry after transient failure
    @Test
    void whatsappTransientFailure_retriesOnlyWhatsappAfterBackoffAndSucceeds() {
        Appointment appt = readyAppointment(3L);
        stubRepositoryFor(appt);
        when(emailService.sendMeetingLinkReadyTracked(any())).thenReturn(true);
        when(whatsAppService.sendMeetingLinkReadyTracked(any())).thenReturn(false, true);

        Appointment first = meetingService.dispatchPendingNotificationsForAppointment(3L);
        assertEquals(NotificationDeliveryStatus.SENT, first.getEmailNotifyStatus());
        assertEquals(NotificationDeliveryStatus.FAILED, first.getWhatsappNotifyStatus());
        assertEquals(1, first.getWhatsappNotifyAttempts());
        assertEquals(clockUtc().plusMinutes(1), first.getWhatsappNotifyNextAttemptAt());

        // Before backoff elapses -> skipped!
        clock.advance(Duration.ofSeconds(30));
        meetingService.dispatchPendingNotificationsForAppointment(3L);
        verify(emailService, times(1)).sendMeetingLinkReadyTracked(any());
        verify(whatsAppService, times(1)).sendMeetingLinkReadyTracked(any());

        // After backoff elapses -> retries WhatsApp ONLY and succeeds!
        clock.advance(Duration.ofSeconds(31));
        Appointment second = meetingService.dispatchPendingNotificationsForAppointment(3L);
        assertEquals(NotificationDeliveryStatus.SENT, second.getWhatsappNotifyStatus());
        assertTrue(Boolean.TRUE.equals(second.getWhatsappMeetingLinkSent()));
        assertEquals(2, second.getWhatsappNotifyAttempts());
        assertNull(second.getWhatsappNotifyNextAttemptAt());
        assertNull(second.getWhatsappNotifyErrorCode());
        assertTrue(Boolean.TRUE.equals(second.getMeetingLinkSent()));

        verify(emailService, times(1)).sendMeetingLinkReadyTracked(any());
        verify(whatsAppService, times(2)).sendMeetingLinkReadyTracked(any());
    }

    // 6. Retry exhaustion + 7. Bounded exponential backoff timing + 10. No retry after FAILED_PERMANENT
    @Test
    void emailExhaustion_appliesExponentialBackoffThenStopsPermanentlyWithoutBreakingMeeting() {
        Appointment appt = readyAppointment(4L);
        appt.setWhatsappMeetingLinkSent(true);
        appt.setWhatsappNotifyStatus(NotificationDeliveryStatus.SENT);
        stubRepositoryFor(appt);
        when(emailService.sendMeetingLinkReadyTracked(any())).thenReturn(false);

        int[] expectedBackoffMinutes = { 1, 2, 4, 8 };
        for (int attempt = 1; attempt <= MeetingService.MAX_NOTIFICATION_ATTEMPTS; attempt++) {
            LocalDateTime before = clockUtc();
            Appointment res = meetingService.dispatchPendingNotificationsForAppointment(4L);
            assertEquals(attempt, res.getEmailNotifyAttempts());
            assertEquals(MeetingStatus.READY, res.getMeetingStatus());
            assertEquals(VALID_MEET_URL, res.getMeetingLink());

            if (attempt < MeetingService.MAX_NOTIFICATION_ATTEMPTS) {
                assertEquals(NotificationDeliveryStatus.FAILED, res.getEmailNotifyStatus());
                assertEquals(before.plusMinutes(expectedBackoffMinutes[attempt - 1]), res.getEmailNotifyNextAttemptAt());
                clock.advance(Duration.ofMinutes(expectedBackoffMinutes[attempt - 1]));
            } else {
                assertEquals(NotificationDeliveryStatus.FAILED_PERMANENT, res.getEmailNotifyStatus());
                assertNull(res.getEmailNotifyNextAttemptAt());
                assertFalse(Boolean.TRUE.equals(res.getEmailMeetingLinkSent()));
                assertFalse(Boolean.TRUE.equals(res.getMeetingLinkSent()));
            }
        }

        // Advance far into the future — terminal FAILED_PERMANENT must NEVER retry again!
        clock.advance(Duration.ofDays(7));
        meetingService.dispatchPendingNotificationsForAppointment(4L);
        verify(emailService, times(MeetingService.MAX_NOTIFICATION_ATTEMPTS)).sendMeetingLinkReadyTracked(any());
        verify(whatsAppService, never()).sendMeetingLinkReadyTracked(any());
    }

    @Test
    void backoffFormula_isExponentialAndStrictlyCappedAtMaxDelay() {
        assertEquals(1, MeetingService.computeNotificationBackoffMinutes(1));
        assertEquals(2, MeetingService.computeNotificationBackoffMinutes(2));
        assertEquals(4, MeetingService.computeNotificationBackoffMinutes(3));
        assertEquals(8, MeetingService.computeNotificationBackoffMinutes(4));
        assertEquals(16, MeetingService.computeNotificationBackoffMinutes(5));
        assertEquals(32, MeetingService.computeNotificationBackoffMinutes(6));
        assertEquals(60, MeetingService.computeNotificationBackoffMinutes(7));
        assertEquals(60, MeetingService.computeNotificationBackoffMinutes(20));
        assertEquals(60, MeetingService.computeNotificationBackoffMinutes(Integer.MAX_VALUE));
    }

    // 8. Application restart recovery (expired IN_PROGRESS leases)
    @Test
    void restartRecovery_reclaimsExpiredLeaseAndFinalizesExhaustedLeaseWithoutResend() {
        // Case A: crashed on attempt 1 -> after lease expires, retries attempt 2 and succeeds.
        Appointment recoverable = readyAppointment(5L);
        recoverable.setEmailNotifyStatus(NotificationDeliveryStatus.IN_PROGRESS);
        recoverable.setEmailNotifyAttempts(1);
        recoverable.setEmailNotifyNextAttemptAt(clockUtc().minusSeconds(1));
        recoverable.setWhatsappMeetingLinkSent(true);
        recoverable.setWhatsappNotifyStatus(NotificationDeliveryStatus.SENT);
        stubRepositoryFor(recoverable);
        when(emailService.sendMeetingLinkReadyTracked(any())).thenReturn(true);

        Appointment recovered = meetingService.dispatchPendingNotificationsForAppointment(5L);
        assertEquals(NotificationDeliveryStatus.SENT, recovered.getEmailNotifyStatus());
        assertEquals(2, recovered.getEmailNotifyAttempts());
        assertTrue(Boolean.TRUE.equals(recovered.getEmailMeetingLinkSent()));

        // Case B: crashed on final attempt 5 -> expired lease transitions straight to FAILED_PERMANENT.
        Appointment exhaustedCrash = readyAppointment(6L);
        exhaustedCrash.setWhatsappNotifyStatus(NotificationDeliveryStatus.IN_PROGRESS);
        exhaustedCrash.setWhatsappNotifyAttempts(MeetingService.MAX_NOTIFICATION_ATTEMPTS);
        exhaustedCrash.setWhatsappNotifyNextAttemptAt(clockUtc().minusSeconds(1));
        exhaustedCrash.setEmailMeetingLinkSent(true);
        exhaustedCrash.setEmailNotifyStatus(NotificationDeliveryStatus.SENT);
        stubRepositoryFor(exhaustedCrash);

        Appointment finalized = meetingService.dispatchPendingNotificationsForAppointment(6L);
        assertEquals(NotificationDeliveryStatus.FAILED_PERMANENT, finalized.getWhatsappNotifyStatus());
        assertNull(finalized.getWhatsappNotifyNextAttemptAt());
        verify(whatsAppService, never()).sendMeetingLinkReadyTracked(any());
    }

    // 9. Concurrent scheduler execution sends each channel at most once
    @Test
    void concurrentSchedulers_leasePreventsDuplicateSendsPerChannel() throws Exception {
        Appointment shared = readyAppointment(7L);
        java.util.concurrent.locks.ReentrantLock dbRowLock = new java.util.concurrent.locks.ReentrantLock();
        PlatformTransactionManager lockedTxManager = mock(PlatformTransactionManager.class);
        lenient().when(lockedTxManager.getTransaction(any())).thenAnswer(inv -> {
            dbRowLock.lock();
            return new SimpleTransactionStatus();
        });
        lenient().doAnswer(inv -> {
            if (dbRowLock.isHeldByCurrentThread()) {
                dbRowLock.unlock();
            }
            return null;
        }).when(lockedTxManager).commit(any());
        lenient().doAnswer(inv -> {
            if (dbRowLock.isHeldByCurrentThread()) {
                dbRowLock.unlock();
            }
            return null;
        }).when(lockedTxManager).rollback(any());

        MeetingService concurrentService = new MeetingService(
                appointmentRepository,
                googleOAuthService,
                calendarGateway,
                meetingAccessService,
                emailService,
                whatsAppService,
                lockedTxManager,
                clock);

        AtomicInteger emailCalls = new AtomicInteger(0);
        AtomicInteger whatsappCalls = new AtomicInteger(0);

        when(appointmentRepository.findByIdForUpdate(7L)).thenReturn(Optional.of(shared));
        when(appointmentRepository.save(any(Appointment.class))).thenAnswer(inv -> inv.getArgument(0));
        when(emailService.sendMeetingLinkReadyTracked(any())).thenAnswer(inv -> {
            emailCalls.incrementAndGet();
            return true;
        });
        when(whatsAppService.sendMeetingLinkReadyTracked(any())).thenAnswer(inv -> {
            whatsappCalls.incrementAndGet();
            return true;
        });

        ExecutorService pool = Executors.newFixedThreadPool(2);
        CountDownLatch start = new CountDownLatch(1);
        Future<Appointment> f1 = pool.submit(() -> {
            start.await();
            return concurrentService.dispatchPendingNotificationsForAppointment(7L);
        });
        Future<Appointment> f2 = pool.submit(() -> {
            start.await();
            return concurrentService.dispatchPendingNotificationsForAppointment(7L);
        });
        start.countDown();
        f1.get();
        f2.get();
        pool.shutdown();

        assertEquals(1, emailCalls.get());
        assertEquals(1, whatsappCalls.get());
        assertEquals(NotificationDeliveryStatus.SENT, shared.getEmailNotifyStatus());
        assertEquals(NotificationDeliveryStatus.SENT, shared.getWhatsappNotifyStatus());
    }

    // 10. Active IN_PROGRESS lease skips resend + 10b. Cancelled appointment skips unsent notifications
    @Test
    void activeLeaseAndSkippedCancellation_neverInvokeProviders() {
        Appointment leased = readyAppointment(8L);
        leased.setEmailNotifyStatus(NotificationDeliveryStatus.IN_PROGRESS);
        leased.setEmailNotifyAttempts(1);
        leased.setEmailNotifyNextAttemptAt(clockUtc().plusMinutes(1));
        leased.setWhatsappNotifyStatus(NotificationDeliveryStatus.FAILED_PERMANENT);
        leased.setWhatsappNotifyAttempts(MeetingService.MAX_NOTIFICATION_ATTEMPTS);
        stubReadOnlyFor(leased);

        meetingService.dispatchPendingNotificationsForAppointment(8L);
        verify(emailService, never()).sendMeetingLinkReadyTracked(any());
        verify(whatsAppService, never()).sendMeetingLinkReadyTracked(any());

        Appointment cancelled = readyAppointment(9L);
        meetingService.scheduleCancellation(cancelled);
        assertEquals(NotificationDeliveryStatus.SKIPPED, cancelled.getEmailNotifyStatus());
        assertEquals(NotificationDeliveryStatus.SKIPPED, cancelled.getWhatsappNotifyStatus());
        assertNull(cancelled.getEmailNotifyNextAttemptAt());
        assertNull(cancelled.getWhatsappNotifyNextAttemptAt());
        stubReadOnlyFor(cancelled);

        meetingService.dispatchPendingNotificationsForAppointment(9L);
        verify(emailService, never()).sendMeetingLinkReadyTracked(any());
        verify(whatsAppService, never()).sendMeetingLinkReadyTracked(any());
    }

    // 11. No notification before a valid Google Meet link is persisted
    @Test
    void noNotificationBeforeValidMeetingLinkPersisted() {
        Appointment pending = readyAppointment(10L);
        pending.setMeetingStatus(MeetingStatus.PENDING);
        pending.setMeetingLink(null);
        stubReadOnlyFor(pending);

        meetingService.dispatchPendingNotificationsForAppointment(10L);

        Appointment nonGoogle = readyAppointment(11L);
        nonGoogle.setMeetingLink("https://evil.example.test/not-meet");
        stubReadOnlyFor(nonGoogle);

        meetingService.dispatchPendingNotificationsForAppointment(11L);

        verify(emailService, never()).sendMeetingLinkReadyTracked(any());
        verify(whatsAppService, never()).sendMeetingLinkReadyTracked(any());
        assertEquals(0, pending.getEmailNotifyAttempts());
        assertEquals(0, pending.getWhatsappNotifyAttempts());
    }

    // Exception inside provider is caught, sanitized, and scheduled for retry
    @Test
    void providerException_isCaughtAndScheduledWithSanitizedErrorCode() {
        Appointment appt = readyAppointment(12L);
        appt.setWhatsappMeetingLinkSent(true);
        appt.setWhatsappNotifyStatus(NotificationDeliveryStatus.SENT);
        stubRepositoryFor(appt);
        when(emailService.sendMeetingLinkReadyTracked(any()))
                .thenThrow(new RuntimeException("patient@example.test https://meet.google.com/secret"));

        Appointment res = meetingService.dispatchPendingNotificationsForAppointment(12L);

        assertEquals(NotificationDeliveryStatus.FAILED, res.getEmailNotifyStatus());
        assertEquals("EMAIL_SEND_EXCEPTION", res.getEmailNotifyErrorCode());
        assertFalse(res.getEmailNotifyErrorCode().contains("patient@example.test"));
        assertFalse(res.getEmailNotifyErrorCode().contains("meet.google.com"));
        assertEquals(clockUtc().plusMinutes(1), res.getEmailNotifyNextAttemptAt());
    }

    // Scheduler delegates due timestamp to repository query
    @Test
    void scheduler_queriesOnlyDueNonTerminalNotifications() {
        Appointment due = readyAppointment(13L);
        MeetingService mockMeeting = mock(MeetingService.class);
        when(appointmentRepository.findDueMeetingWork(any())).thenReturn(List.of());
        when(appointmentRepository.findReadyWithUnsentNotifications(any())).thenReturn(List.of(due));

        MeetingRetryScheduler scheduler = new MeetingRetryScheduler(appointmentRepository, mockMeeting);
        scheduler.processDueMeetingWork();

        verify(appointmentRepository, times(1)).findReadyWithUnsentNotifications(any(LocalDateTime.class));
        verify(mockMeeting, times(1)).dispatchPendingNotificationsForAppointment(13L);
    }
}
