package com.karnaclinic.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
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
import java.util.Optional;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.SimpleTransactionStatus;

import com.karnaclinic.controller.MeetingController;
import com.karnaclinic.dto.MeetingAccessResponseDTO;
import com.karnaclinic.entity.Appointment;
import com.karnaclinic.entity.GoogleOAuthCredential;
import com.karnaclinic.entity.MeetingStatus;
import com.karnaclinic.repository.AppointmentRepository;
import com.karnaclinic.repository.GoogleOAuthCredentialRepository;
import com.karnaclinic.service.GoogleCalendarGateway.CalendarEventCommand;
import com.karnaclinic.service.GoogleCalendarGateway.CalendarMeetingResult;
import com.karnaclinic.service.GoogleCalendarGateway.GoogleApiException;

/**
 * Isolated unit tests verifying the Google Meet migration without real Google credentials,
 * network access, or a live PostgreSQL database.
 */
@ExtendWith(MockitoExtension.class)
class GoogleMeetMigrationTests {

    private static final String TEST_HMAC_SECRET = "unit-test-hmac-secret-not-for-prod-123456";
    private static final String TEST_AES_KEY_B64 = "MDEyMzQ1Njc4OWFiY2RlZjAxMjM0NTY3ODlhYmNkZWY=";
    private static final String VALID_MEET_URL = "https://meet.google.com/abc-defg-hij";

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
    @Mock
    private GoogleOAuthCredentialRepository credentialRepository;
    @Mock
    private AppointmentService appointmentService;

    private MeetingAccessService meetingAccessService;
    private MeetingService meetingService;

    @BeforeEach
    void setUp() {
        SecurityContextHolder.clearContext();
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

    private Appointment baseAppointment() {
        return Appointment.builder()
                .id(42L)
                .appointmentId("KC-42")
                .fullName("Test Patient")
                .phone("9000000001")
                .email("patient@example.test")
                .doctorId(7L)
                .doctorName("Dr. Example")
                .specialization("General")
                .appointmentDate(LocalDate.of(2026, 12, 30))
                .slot("10:30 AM")
                .status("BOOKED")
                .paymentStatus("SUCCESS")
                .meetingProvider(MeetingStatus.PROVIDER_GOOGLE_MEET)
                .meetingStatus(MeetingStatus.PENDING)
                .meetingAttempts(0)
                .confirmationSent(false)
                .meetingLinkSent(false)
                .emailMeetingLinkSent(false)
                .whatsappMeetingLinkSent(false)
                .build();
    }

    private void stubSaveReturnsArgument() {
        when(appointmentRepository.save(any(Appointment.class)))
                .thenAnswer(invocation -> invocation.getArgument(0));
    }

    @Test
    void successfulMeetingCreation_persistsReadyStatusAndNotifies() {
        Appointment appt = baseAppointment();
        when(appointmentRepository.findByIdForUpdate(42L)).thenReturn(Optional.of(appt));
        stubSaveReturnsArgument();
        when(googleOAuthService.getValidAccessToken()).thenReturn("mock-access-token");
        when(calendarGateway.createMeetEvent(eq("mock-access-token"), any(CalendarEventCommand.class)))
                .thenReturn(new CalendarMeetingResult("evt-123", VALID_MEET_URL));
        when(emailService.sendMeetingLinkReadyTracked(any())).thenReturn(true);
        when(whatsAppService.sendMeetingLinkReadyTracked(any())).thenReturn(true);

        Appointment result = meetingService.provisionMeetingForAppointment(42L);

        assertEquals(MeetingStatus.READY, result.getMeetingStatus());
        assertEquals("evt-123", result.getGoogleEventId());
        assertEquals(VALID_MEET_URL, result.getMeetingLink());
        assertEquals("kc-meet-KC-42", result.getMeetingRequestId());
        assertNull(result.getMeetingErrorCode());
        assertNull(result.getMeetingNextAttemptAt());
        assertTrue(Boolean.TRUE.equals(result.getEmailMeetingLinkSent()));
        assertTrue(Boolean.TRUE.equals(result.getWhatsappMeetingLinkSent()));
        assertTrue(Boolean.TRUE.equals(result.getMeetingLinkSent()));

        verify(emailService).sendMeetingLinkReadyTracked(result);
        verify(whatsAppService).sendMeetingLinkReadyTracked(result);
    }

    @Test
    void duplicateMeetingRequest_isIdempotentAndSkipsGoogleApi() {
        Appointment alreadyReady = baseAppointment();
        alreadyReady.setMeetingStatus(MeetingStatus.READY);
        alreadyReady.setGoogleEventId("evt-existing");
        alreadyReady.setMeetingLink(VALID_MEET_URL);
        alreadyReady.setMeetingRequestId("kc-meet-KC-42");

        when(appointmentRepository.findByIdForUpdate(42L)).thenReturn(Optional.of(alreadyReady));

        Appointment result = meetingService.provisionMeetingForAppointment(42L);

        assertEquals("evt-existing", result.getGoogleEventId());
        assertEquals(VALID_MEET_URL, result.getMeetingLink());
        verify(calendarGateway, never()).createMeetEvent(any(), any());
        verify(calendarGateway, never()).updateMeetEvent(any(), any(), any());
        verify(emailService, never()).sendMeetingLinkReadyTracked(any());
    }

    @Test
    void googleApiFailure_schedulesRetryAndSuppressesFalseNotifications() {
        Appointment appt = baseAppointment();
        when(appointmentRepository.findByIdForUpdate(42L)).thenReturn(Optional.of(appt));
        stubSaveReturnsArgument();
        when(googleOAuthService.getValidAccessToken()).thenReturn("mock-access-token");
        when(calendarGateway.createMeetEvent(eq("mock-access-token"), any(CalendarEventCommand.class)))
                .thenThrow(new GoogleApiException("GOOGLE_CALENDAR_HTTP_503", "Unavailable", true, false, null));

        Appointment result = meetingService.provisionMeetingForAppointment(42L);

        assertEquals(MeetingStatus.FAILED, result.getMeetingStatus());
        assertNull(result.getMeetingLink());
        assertEquals("GOOGLE_CALENDAR_HTTP_503", result.getMeetingErrorCode());
        assertNotNull(result.getMeetingNextAttemptAt());
        assertFalse(Boolean.TRUE.equals(result.getMeetingLinkSent()));

        verify(emailService, never()).sendMeetingLinkReadyTracked(any());
        verify(whatsAppService, never()).sendMeetingLinkReadyTracked(any());
    }

    @Test
    void expiredAccessToken_clearsCacheRefreshesAndRetriesOnce() {
        Appointment appt = baseAppointment();
        when(appointmentRepository.findByIdForUpdate(42L)).thenReturn(Optional.of(appt));
        stubSaveReturnsArgument();
        when(googleOAuthService.getValidAccessToken()).thenReturn("expired-token", "fresh-token");
        when(calendarGateway.createMeetEvent(eq("expired-token"), any(CalendarEventCommand.class)))
                .thenThrow(new GoogleApiException("GOOGLE_CALENDAR_HTTP_401", "Unauthorized", true, false, null));
        when(calendarGateway.createMeetEvent(eq("fresh-token"), any(CalendarEventCommand.class)))
                .thenReturn(new CalendarMeetingResult("evt-401-ok", VALID_MEET_URL));

        Appointment result = meetingService.provisionMeetingForAppointment(42L);

        assertEquals(MeetingStatus.READY, result.getMeetingStatus());
        assertEquals(VALID_MEET_URL, result.getMeetingLink());
        verify(googleOAuthService, times(1)).clearCachedAccessToken();
        verify(calendarGateway, times(1)).createMeetEvent(eq("expired-token"), any());
        verify(calendarGateway, times(1)).createMeetEvent(eq("fresh-token"), any());
    }

    @Test
    void refreshTokenFailure_marksCredentialDisconnectedAndHidesSecret() {
        GoogleTokenCryptoService cryptoService = new GoogleTokenCryptoService(TEST_AES_KEY_B64);
        String encryptedRefresh = cryptoService.encrypt("super-secret-refresh-token-value");

        GoogleOAuthCredential credential = GoogleOAuthCredential.builder()
                .id(GoogleOAuthCredential.CLINIC_CREDENTIAL_ID)
                .status(GoogleOAuthCredential.STATUS_CONNECTED)
                .encryptedRefreshToken(encryptedRefresh)
                .updatedAt(LocalDateTime.now(ZoneOffset.UTC))
                .build();

        when(credentialRepository.findById(GoogleOAuthCredential.CLINIC_CREDENTIAL_ID))
                .thenReturn(Optional.of(credential));
        when(calendarGateway.refreshAccessToken("super-secret-refresh-token-value"))
                .thenThrow(new GoogleApiException("GOOGLE_OAUTH_INVALID_GRANT", "Token revoked", false, true, null));

        GoogleOAuthService oauthService = new GoogleOAuthService(
                credentialRepository,
                mock(com.karnaclinic.repository.GoogleOAuthPendingStateRepository.class),
                calendarGateway,
                cryptoService,
                "cid",
                "https://example.test/oauth2/callback/google",
                TEST_HMAC_SECRET,
                java.time.Clock.systemUTC());

        GoogleApiException thrown = null;
        try {
            oauthService.getValidAccessToken();
        } catch (GoogleApiException ex) {
            thrown = ex;
        }

        assertNotNull(thrown);
        assertTrue(thrown.isAuthRevoked());
        assertEquals("DISCONNECTED", credential.getStatus());
        assertEquals("GOOGLE_OAUTH_INVALID_GRANT", credential.getLastError());
        assertFalse(thrown.getMessage().contains("super-secret-refresh-token-value"));
        verify(credentialRepository).save(credential);
    }

    @Test
    void appointmentCancellation_deletesCalendarEventAndMarksCancelled() {
        Appointment appt = baseAppointment();
        appt.setGoogleEventId("evt-cancel-1");
        appt.setMeetingLink(VALID_MEET_URL);
        appt.setMeetingStatus(MeetingStatus.READY);

        meetingService.scheduleCancellation(appt);
        assertEquals(MeetingStatus.CANCEL_PENDING, appt.getMeetingStatus());
        assertEquals(0, appt.getMeetingAttempts());
        assertNull(appt.getMeetingLink());

        when(appointmentRepository.findById(42L)).thenReturn(Optional.of(appt));
        stubSaveReturnsArgument();
        when(googleOAuthService.getValidAccessToken()).thenReturn("mock-access-token");

        Appointment cancelled = meetingService.cancelMeetingForAppointment(42L);

        assertEquals(MeetingStatus.CANCELLED, cancelled.getMeetingStatus());
        assertNull(cancelled.getMeetingLink());
        assertNull(cancelled.getMeetingNextAttemptAt());
        verify(calendarGateway).deleteEvent("mock-access-token", "evt-cancel-1");
    }

    @Test
    void appointmentRescheduling_updatesExistingEventAndResetsReminderFlags() {
        Appointment appt = baseAppointment();
        appt.setGoogleEventId("evt-resched-1");
        appt.setMeetingLink(VALID_MEET_URL);
        appt.setMeetingStatus(MeetingStatus.READY);
        appt.setReminderSent(true);
        appt.setMeetingLinkSent(true);
        appt.setEmailMeetingLinkSent(true);
        appt.setWhatsappMeetingLinkSent(true);

        when(appointmentRepository.findById(42L)).thenReturn(Optional.of(appt));
        when(appointmentRepository.findByIdForUpdate(42L)).thenReturn(Optional.of(appt));
        stubSaveReturnsArgument();
        when(googleOAuthService.getValidAccessToken()).thenReturn("mock-access-token");
        when(calendarGateway.updateMeetEvent(eq("mock-access-token"), eq("evt-resched-1"), any()))
                .thenReturn(new CalendarMeetingResult("evt-resched-1", VALID_MEET_URL));
        when(emailService.sendMeetingLinkReadyTracked(any())).thenReturn(true);
        when(whatsAppService.sendMeetingLinkReadyTracked(any())).thenReturn(true);

        LocalDate newDate = LocalDate.of(2027, 1, 5);
        Appointment updated = meetingService.rescheduleMeeting(42L, newDate, "11:00 AM");

        assertEquals(newDate, updated.getAppointmentDate());
        assertEquals("11:00 AM", updated.getSlot());
        assertFalse(Boolean.TRUE.equals(updated.getReminderSent()));
        assertEquals(MeetingStatus.READY, updated.getMeetingStatus());
        verify(calendarGateway).updateMeetEvent(eq("mock-access-token"), eq("evt-resched-1"), any());
        verify(calendarGateway, never()).createMeetEvent(any(), any());
    }

    @Test
    void unauthorizedMeetingAccess_returnsForbiddenAndHidesMeetUrl() {
        Appointment appt = baseAppointment();
        appt.setMeetingStatus(MeetingStatus.READY);
        appt.setMeetingLink(VALID_MEET_URL);
        when(appointmentService.getAppointmentById(42L)).thenReturn(appt);

        MeetingController controller = new MeetingController(
                appointmentService, meetingAccessService, meetingService);

        ResponseEntity<?> noToken = controller.getAuthorizedMeetingLink(42L, null);
        assertEquals(HttpStatus.FORBIDDEN, noToken.getStatusCode());
        assertFalse(String.valueOf(noToken.getBody()).contains("meet.google.com"));

        String wrongApptToken = meetingAccessService.generateToken("KC-999", "PATIENT");
        ResponseEntity<?> wrongToken = controller.getAuthorizedMeetingLink(42L, wrongApptToken);
        assertEquals(HttpStatus.FORBIDDEN, wrongToken.getStatusCode());
        assertFalse(String.valueOf(wrongToken.getBody()).contains("meet.google.com"));

        String validToken = meetingAccessService.generateToken("KC-42", "PATIENT");
        ResponseEntity<?> authorized = controller.getAuthorizedMeetingLink(42L, validToken);
        assertEquals(HttpStatus.OK, authorized.getStatusCode());
        MeetingAccessResponseDTO dto = (MeetingAccessResponseDTO) authorized.getBody();
        assertNotNull(dto);
        assertEquals(VALID_MEET_URL, dto.getMeetingLink());
        assertEquals(MeetingStatus.READY, dto.getMeetingStatus());
    }

    @Test
    void missingOrInvalidMeetingUrl_marksFailedPermanentAndNeverExposesBadUrl() {
        Appointment appt = baseAppointment();
        when(appointmentRepository.findByIdForUpdate(42L)).thenReturn(Optional.of(appt));
        stubSaveReturnsArgument();
        when(googleOAuthService.getValidAccessToken()).thenReturn("mock-access-token");
        when(calendarGateway.createMeetEvent(eq("mock-access-token"), any(CalendarEventCommand.class)))
                .thenReturn(new CalendarMeetingResult("evt-bad-url", "https://meet.jit.si/KarnaClinic-KC-42"));

        Appointment result = meetingService.provisionMeetingForAppointment(42L);

        assertEquals(MeetingStatus.FAILED_PERMANENT, result.getMeetingStatus());
        assertEquals("INVALID_MEET_URL", result.getMeetingErrorCode());
        assertNull(result.getMeetingLink());
        assertNull(result.getMeetingNextAttemptAt());
        verify(emailService, never()).sendMeetingLinkReadyTracked(any());
        verify(whatsAppService, never()).sendMeetingLinkReadyTracked(any());
    }

    @Test
    void notificationFailure_preservesReadyMeetingWithoutDuplicatingEvent() {
        Appointment appt = baseAppointment();
        when(appointmentRepository.findByIdForUpdate(42L)).thenReturn(Optional.of(appt));
        stubSaveReturnsArgument();
        when(googleOAuthService.getValidAccessToken()).thenReturn("mock-access-token");
        when(calendarGateway.createMeetEvent(eq("mock-access-token"), any(CalendarEventCommand.class)))
                .thenReturn(new CalendarMeetingResult("evt-notif-fail", VALID_MEET_URL));
        when(emailService.sendMeetingLinkReadyTracked(any())).thenReturn(false);
        when(whatsAppService.sendMeetingLinkReadyTracked(any())).thenReturn(false);

        Appointment result = meetingService.provisionMeetingForAppointment(42L);

        assertEquals(MeetingStatus.READY, result.getMeetingStatus());
        assertEquals("evt-notif-fail", result.getGoogleEventId());
        assertEquals(VALID_MEET_URL, result.getMeetingLink());
        assertFalse(Boolean.TRUE.equals(result.getEmailMeetingLinkSent()));
        assertFalse(Boolean.TRUE.equals(result.getWhatsappMeetingLinkSent()));
        assertFalse(Boolean.TRUE.equals(result.getMeetingLinkSent()));
        verify(calendarGateway, times(1)).createMeetEvent(any(), any());
    }
}
