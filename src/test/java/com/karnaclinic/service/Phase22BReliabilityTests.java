package com.karnaclinic.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.Base64;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.SimpleTransactionStatus;
import org.springframework.web.client.RestClientException;
import org.springframework.web.client.RestTemplate;

import com.karnaclinic.entity.Appointment;
import com.karnaclinic.entity.MeetingStatus;
import com.karnaclinic.repository.AppointmentRepository;
import com.karnaclinic.service.GoogleCalendarGateway.CalendarEventCommand;
import com.karnaclinic.service.GoogleCalendarGateway.CalendarMeetingResult;
import com.karnaclinic.service.GoogleCalendarGateway.GoogleApiException;

/**
 * Phase 2.2B automated reliability & notification tests covering:
 * <ul>
 *   <li>GM-CR-04: Independent Email/WhatsApp delivery flags, partial failure retry, real swallowed-error reporting.</li>
 *   <li>GM-CR-05: Concurrent claim lease, deterministic Calendar event IDs, timeout/DB-failure recovery.</li>
 *   <li>GM-CR-06: Terminal states, scheduler exhaustion, expired IN_PROGRESS lease recovery.</li>
 *   <li>GM-CR-08: Shared HTTP 401 refresh on reschedule & cancel, link preservation on transient reschedule failure.</li>
 *   <li>GM-CR-10: Strict 32-byte Base64 AES key validation, minimum 28-byte GCM payload, tamper rejection.</li>
 *   <li>GM-CR-11: Independent cancellation retry budget, non-retryable malformed slot handling.</li>
 * </ul>
 */
@ExtendWith(MockitoExtension.class)
class Phase22BReliabilityTests {

    private static final String TEST_HMAC_SECRET = "phase22b-unit-test-secret-not-for-prod-789";
    private static final String TEST_AES_KEY_B64 = "MDEyMzQ1Njc4OWFiY2RlZjAxMjM0NTY3ODlhYmNkZWY=";
    private static final String VALID_MEET_URL = "https://meet.google.com/rel-test-room";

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

    private MeetingAccessService meetingAccessService;
    private MeetingService meetingService;

    @BeforeEach
    void setUp() {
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
                txManager);
    }

    private Appointment pendingAppointment(Long id) {
        return Appointment.builder()
                .id(id)
                .appointmentId("KC-" + id)
                .fullName("Synthetic Patient")
                .phone("9000000011")
                .email("patient@example.test")
                .doctorId(7L)
                .doctorName("Dr. Test")
                .specialization("General")
                .appointmentDate(LocalDate.of(2027, 2, 1))
                .slot("10:00 AM")
                .status("BOOKED")
                .paymentStatus("SUCCESS")
                .meetingProvider(MeetingStatus.PROVIDER_GOOGLE_MEET)
                .meetingStatus(MeetingStatus.PENDING)
                .meetingAttempts(0)
                .emailMeetingLinkSent(false)
                .whatsappMeetingLinkSent(false)
                .meetingLinkSent(false)
                .build();
    }

    // =========================================================================
    // GM-CR-04: Independent Email & WhatsApp Delivery Tracking
    // =========================================================================

    @Test
    void notifications_emailSucceedsWhatsappFails_retriesOnlyWhatsapp() {
        Appointment appt = pendingAppointment(101L);
        when(appointmentRepository.findByIdForUpdate(101L)).thenReturn(Optional.of(appt));
        when(appointmentRepository.save(any())).thenAnswer(inv -> inv.getArgument(0));
        when(googleOAuthService.getValidAccessToken()).thenReturn("tok");
        when(calendarGateway.createMeetEvent(eq("tok"), any()))
                .thenReturn(new CalendarMeetingResult("evt-101", VALID_MEET_URL));

        when(emailService.sendMeetingLinkReadyTracked(any())).thenReturn(true);
        when(whatsAppService.sendMeetingLinkReadyTracked(any())).thenReturn(false, true);

        // First attempt: email OK, WhatsApp FAILED with backoff scheduled
        Appointment afterFirst = meetingService.provisionMeetingForAppointment(101L);
        assertTrue(Boolean.TRUE.equals(afterFirst.getEmailMeetingLinkSent()));
        assertFalse(Boolean.TRUE.equals(afterFirst.getWhatsappMeetingLinkSent()));
        assertFalse(Boolean.TRUE.equals(afterFirst.getMeetingLinkSent()));
        assertEquals("FAILED", afterFirst.getWhatsappNotifyStatus());
        assertNotNull(afterFirst.getWhatsappNotifyNextAttemptAt());

        // Simulate backoff window elapsing before next scheduler tick.
        afterFirst.setWhatsappNotifyNextAttemptAt(LocalDateTime.now(ZoneOffset.UTC).minusSeconds(1));

        // Retry: must invoke WhatsApp ONLY — never duplicate Email or Google Calendar!
        Appointment afterRetry = meetingService.dispatchPendingNotificationsForAppointment(101L);
        assertTrue(Boolean.TRUE.equals(afterRetry.getEmailMeetingLinkSent()));
        assertTrue(Boolean.TRUE.equals(afterRetry.getWhatsappMeetingLinkSent()));
        assertTrue(Boolean.TRUE.equals(afterRetry.getMeetingLinkSent()));

        verify(emailService, times(1)).sendMeetingLinkReadyTracked(any());
        verify(whatsAppService, times(2)).sendMeetingLinkReadyTracked(any());
        verify(calendarGateway, times(1)).createMeetEvent(any(), any());
    }

    @Test
    void notifications_realEmailAndWhatsappServicesReportHttpFailuresAccurately() {
        Appointment ready = pendingAppointment(102L);
        ready.setMeetingStatus(MeetingStatus.READY);
        ready.setMeetingLink(VALID_MEET_URL);

        RestTemplate failingRest = mock(RestTemplate.class);
        when(failingRest.postForEntity(anyString(), any(HttpEntity.class), eq(String.class)))
                .thenThrow(new RestClientException("Simulated 500"));

        EmailService realEmail = new EmailService(meetingAccessService) {
            @Override
            RestTemplate createRestTemplate() {
                return failingRest;
            }
        };
        ReflectionTestUtils.setField(realEmail, "brevoApiKey", "test-key");
        ReflectionTestUtils.setField(realEmail, "adminEmail", "admin@example.test");
        assertFalse(realEmail.sendMeetingLinkReadyTracked(ready));

        WhatsAppService realWhatsApp = new WhatsAppService(failingRest, meetingAccessService);
        ReflectionTestUtils.setField(realWhatsApp, "whatsappApiUrl", "https://graph.example.test");
        ReflectionTestUtils.setField(realWhatsApp, "phoneNumberId", "123");
        ReflectionTestUtils.setField(realWhatsApp, "accessToken", "test-tok");
        ReflectionTestUtils.setField(realWhatsApp, "appointmentTemplateName", "tpl_appt");
        ReflectionTestUtils.setField(realWhatsApp, "adminAppointmentTemplateName", "tpl_admin");
        ReflectionTestUtils.setField(realWhatsApp, "adminNumber1", "9000000099");
        assertFalse(realWhatsApp.sendMeetingLinkReadyTracked(ready));

        RestTemplate okRest = mock(RestTemplate.class);
        when(okRest.postForEntity(anyString(), any(HttpEntity.class), eq(String.class)))
                .thenReturn(new ResponseEntity<>("{}", HttpStatus.OK));
        WhatsAppService okWhatsApp = new WhatsAppService(okRest, meetingAccessService);
        ReflectionTestUtils.setField(okWhatsApp, "whatsappApiUrl", "https://graph.example.test");
        ReflectionTestUtils.setField(okWhatsApp, "phoneNumberId", "123");
        ReflectionTestUtils.setField(okWhatsApp, "accessToken", "test-tok");
        ReflectionTestUtils.setField(okWhatsApp, "appointmentTemplateName", "tpl_appt");
        ReflectionTestUtils.setField(okWhatsApp, "adminAppointmentTemplateName", "tpl_admin");
        assertTrue(okWhatsApp.sendMeetingLinkReadyTracked(ready));
    }

    // =========================================================================
    // GM-CR-05: Concurrency, Lease Claim & Deterministic Calendar Event ID
    // =========================================================================

    @Test
    void concurrency_twoThreadsProvisioningSameAppointmentCreateAtMostOneEvent() throws Exception {
        Appointment shared = pendingAppointment(201L);
        Object lock = new Object();
        AtomicInteger createCalls = new AtomicInteger(0);

        when(appointmentRepository.findByIdForUpdate(201L)).thenAnswer(inv -> {
            synchronized (lock) {
                return Optional.of(shared);
            }
        });
        when(appointmentRepository.save(any(Appointment.class))).thenAnswer(inv -> {
            synchronized (lock) {
                return inv.getArgument(0);
            }
        });
        when(googleOAuthService.getValidAccessToken()).thenReturn("tok");
        when(calendarGateway.createMeetEvent(eq("tok"), any())).thenAnswer(inv -> {
            createCalls.incrementAndGet();
            Thread.sleep(50);
            return new CalendarMeetingResult("evt-201", VALID_MEET_URL);
        });
        when(emailService.sendMeetingLinkReadyTracked(any())).thenReturn(true);
        when(whatsAppService.sendMeetingLinkReadyTracked(any())).thenReturn(true);

        ExecutorService pool = Executors.newFixedThreadPool(2);
        CountDownLatch start = new CountDownLatch(1);
        Future<Appointment> f1 = pool.submit(() -> {
            start.await();
            synchronized (lock) {
                // Simulate serialized DB claim inside findByIdForUpdate
                return meetingService.provisionMeetingForAppointment(201L);
            }
        });
        Future<Appointment> f2 = pool.submit(() -> {
            start.await();
            synchronized (lock) {
                return meetingService.provisionMeetingForAppointment(201L);
            }
        });
        start.countDown();
        f1.get();
        f2.get();
        pool.shutdown();

        assertEquals(1, createCalls.get());
    }

    @Test
    void idempotency_deterministicEventIdIsStableAndValidBase32Hex() {
        String id1 = GoogleCalendarApiGateway.deriveDeterministicEventId("kc-meet-KC-99");
        String id2 = GoogleCalendarApiGateway.deriveDeterministicEventId("kc-meet-KC-99");
        String idOther = GoogleCalendarApiGateway.deriveDeterministicEventId("kc-meet-KC-100");

        assertEquals(id1, id2);
        assertNotEquals(id1, idOther);
        assertTrue(id1.matches("^[a-v0-9]{32}$"), "Event ID must be lowercase base32hex: " + id1);
    }

    @Test
    void leaseRecovery_expiredInProgressLeaseIsReclaimedAfterRestart() {
        Appointment crashed = pendingAppointment(202L);
        crashed.setMeetingStatus(MeetingStatus.IN_PROGRESS);
        crashed.setMeetingAttempts(1);
        crashed.setMeetingNextAttemptAt(LocalDateTime.now(ZoneOffset.UTC).minusMinutes(5));

        when(appointmentRepository.findByIdForUpdate(202L)).thenReturn(Optional.of(crashed));
        when(appointmentRepository.save(any())).thenAnswer(inv -> inv.getArgument(0));
        when(googleOAuthService.getValidAccessToken()).thenReturn("tok");
        when(calendarGateway.createMeetEvent(eq("tok"), any()))
                .thenReturn(new CalendarMeetingResult("evt-recovered", VALID_MEET_URL));
        when(emailService.sendMeetingLinkReadyTracked(any())).thenReturn(true);
        when(whatsAppService.sendMeetingLinkReadyTracked(any())).thenReturn(true);

        Appointment recovered = meetingService.provisionMeetingForAppointment(202L);
        assertEquals(MeetingStatus.READY, recovered.getMeetingStatus());
        assertEquals("evt-recovered", recovered.getGoogleEventId());
        assertEquals(2, recovered.getMeetingAttempts());
    }

    // =========================================================================
    // GM-CR-06 & GM-CR-11: Scheduler Exhaustion, Terminal States & Budgets
    // =========================================================================

    @Test
    void scheduler_skipsExhaustedJobsAndRetriesOnlyUnsentNotifications() {
        Appointment exhausted = pendingAppointment(301L);
        exhausted.setMeetingStatus(MeetingStatus.FAILED);
        exhausted.setMeetingAttempts(MeetingService.MAX_ATTEMPTS);

        Appointment cancelDue = pendingAppointment(302L);
        cancelDue.setMeetingStatus(MeetingStatus.CANCEL_PENDING);
        cancelDue.setMeetingAttempts(1);

        Appointment readyUnsent = pendingAppointment(303L);
        readyUnsent.setMeetingStatus(MeetingStatus.READY);
        readyUnsent.setMeetingLink(VALID_MEET_URL);
        readyUnsent.setEmailMeetingLinkSent(true);
        readyUnsent.setWhatsappMeetingLinkSent(false);

        MeetingService mockMeeting = mock(MeetingService.class);
        when(appointmentRepository.findDueMeetingWork(any())).thenReturn(List.of(exhausted, cancelDue));
        when(appointmentRepository.findReadyWithUnsentNotifications(any())).thenReturn(List.of(readyUnsent));

        MeetingRetryScheduler scheduler = new MeetingRetryScheduler(appointmentRepository, mockMeeting);
        scheduler.processDueMeetingWork();

        verify(mockMeeting, never()).provisionMeetingForAppointment(301L);
        verify(mockMeeting, times(1)).cancelMeetingForAppointment(302L);
        verify(mockMeeting, times(1)).dispatchPendingNotificationsForAppointment(303L);
    }

    @Test
    void cancelAndCreation_separateRetryBudgetsAndTerminalStates() {
        // Appointment that needed 5 creation attempts still gets a fresh cancel budget!
        Appointment lateCancel = pendingAppointment(304L);
        lateCancel.setMeetingAttempts(5);
        lateCancel.setGoogleEventId("evt-304");
        lateCancel.setMeetingStatus(MeetingStatus.READY);

        meetingService.scheduleCancellation(lateCancel);
        assertEquals(MeetingStatus.CANCEL_PENDING, lateCancel.getMeetingStatus());
        assertEquals(0, lateCancel.getMeetingAttempts());

        when(appointmentRepository.findById(304L)).thenReturn(Optional.of(lateCancel));
        when(appointmentRepository.save(any())).thenAnswer(inv -> inv.getArgument(0));
        when(googleOAuthService.getValidAccessToken()).thenReturn("stale-tok", "fresh-tok");
        org.mockito.Mockito.doThrow(new GoogleApiException("GOOGLE_CALENDAR_HTTP_401", "Expired", true, false, null))
                .when(calendarGateway).deleteEvent("stale-tok", "evt-304");
        org.mockito.Mockito.doThrow(new GoogleApiException("GOOGLE_CALENDAR_HTTP_503", "Down", true, false, null))
                .when(calendarGateway).deleteEvent("fresh-tok", "evt-304");

        Appointment afterOneFail = meetingService.cancelMeetingForAppointment(304L);
        assertEquals(MeetingStatus.CANCEL_PENDING, afterOneFail.getMeetingStatus());
        assertEquals(1, afterOneFail.getMeetingAttempts());
        assertNotNull(afterOneFail.getMeetingNextAttemptAt());
        verify(googleOAuthService, times(1)).clearCachedAccessToken();
    }

    @Test
    void invalidSlotFormat_failsPermanentlyWithoutRetrying() {
        Appointment badSlot = pendingAppointment(305L);
        badSlot.setSlot("NOT-A-TIME");
        when(appointmentRepository.findByIdForUpdate(305L)).thenReturn(Optional.of(badSlot));
        when(appointmentRepository.save(any())).thenAnswer(inv -> inv.getArgument(0));

        Appointment result = meetingService.provisionMeetingForAppointment(305L);
        assertEquals(MeetingStatus.FAILED_PERMANENT, result.getMeetingStatus());
        assertEquals("INVALID_SLOT_FORMAT", result.getMeetingErrorCode());
        assertNull(result.getMeetingNextAttemptAt());
        verify(calendarGateway, never()).createMeetEvent(any(), any());
    }

    @Test
    void exhaustedCancel_transitionsToCancelFailedTerminalState() {
        Appointment cancelAppt = pendingAppointment(306L);
        cancelAppt.setGoogleEventId("evt-306");
        cancelAppt.setMeetingStatus(MeetingStatus.CANCEL_PENDING);
        cancelAppt.setMeetingAttempts(MeetingService.MAX_ATTEMPTS - 1);

        when(appointmentRepository.findById(306L)).thenReturn(Optional.of(cancelAppt));
        when(appointmentRepository.save(any())).thenAnswer(inv -> inv.getArgument(0));
        when(googleOAuthService.getValidAccessToken()).thenReturn("tok");
        org.mockito.Mockito.doThrow(new GoogleApiException("GOOGLE_CALENDAR_HTTP_503", "Down", true, false, null))
                .when(calendarGateway).deleteEvent("tok", "evt-306");

        Appointment result = meetingService.cancelMeetingForAppointment(306L);
        assertEquals(MeetingStatus.CANCEL_FAILED, result.getMeetingStatus());
        assertNull(result.getMeetingNextAttemptAt());
    }

    // =========================================================================
    // GM-CR-08: HTTP 401 Retry on Reschedule/Cancel & Link Preservation
    // =========================================================================

    @Test
    void reschedule_transientFailurePreservesLinkAndRetries401() {
        Appointment appt = pendingAppointment(401L);
        appt.setGoogleEventId("evt-401");
        appt.setMeetingStatus(MeetingStatus.READY);
        appt.setMeetingLink(VALID_MEET_URL);

        when(appointmentRepository.findById(401L)).thenReturn(Optional.of(appt));
        when(appointmentRepository.findByIdForUpdate(401L)).thenReturn(Optional.of(appt));
        when(appointmentRepository.save(any())).thenAnswer(inv -> inv.getArgument(0));
        when(googleOAuthService.getValidAccessToken()).thenReturn("stale-tok", "fresh-tok");
        when(calendarGateway.updateMeetEvent(eq("stale-tok"), eq("evt-401"), any()))
                .thenThrow(new GoogleApiException("GOOGLE_CALENDAR_HTTP_401", "Expired", true, false, null));
        when(calendarGateway.updateMeetEvent(eq("fresh-tok"), eq("evt-401"), any()))
                .thenThrow(new GoogleApiException("GOOGLE_CALENDAR_HTTP_503", "Unavailable", true, false, null));

        Appointment afterFail = meetingService.rescheduleMeeting(401L, LocalDate.of(2027, 2, 10), "11:30 AM");
        assertEquals(MeetingStatus.FAILED, afterFail.getMeetingStatus());
        assertEquals(VALID_MEET_URL, afterFail.getMeetingLink()); // Preserved!
        assertNotNull(afterFail.getMeetingNextAttemptAt());
        verify(googleOAuthService, times(1)).clearCachedAccessToken();
    }

    // =========================================================================
    // GM-CR-10: AES-256-GCM Strict Key & Payload Length Validation
    // =========================================================================

    @Test
    void crypto_enforces32ByteBase64KeyAndMinimum28BytePayload() {
        GoogleTokenCryptoService weakKey = new GoogleTokenCryptoService("not-a-32-byte-base64-key");
        assertThrows(IllegalStateException.class, () -> weakKey.encrypt("refresh-token"));

        GoogleTokenCryptoService shortKey = new GoogleTokenCryptoService(
                Base64.getEncoder().encodeToString(new byte[16]));
        assertThrows(IllegalStateException.class, () -> shortKey.encrypt("refresh-token"));

        GoogleTokenCryptoService valid = new GoogleTokenCryptoService(TEST_AES_KEY_B64);
        String c1 = valid.encrypt("refresh-token");
        String c2 = valid.encrypt("refresh-token");
        assertNotEquals(c1, c2); // Random 12-byte IV
        assertEquals("refresh-token", valid.decrypt(c1));

        // Truncated (< 28 bytes) rejected
        String truncated = Base64.getEncoder().encodeToString(new byte[20]);
        assertThrows(IllegalStateException.class, () -> valid.decrypt(truncated));

        // Tampered auth tag/ciphertext rejected
        byte[] raw = Base64.getDecoder().decode(c1);
        raw[raw.length - 1] ^= 0x01;
        String tampered = Base64.getEncoder().encodeToString(raw);
        assertThrows(IllegalStateException.class, () -> valid.decrypt(tampered));
    }
}
