package com.karnaclinic.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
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
import java.util.Optional;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.SimpleTransactionStatus;

import com.karnaclinic.entity.Appointment;
import com.karnaclinic.entity.MeetingStatus;
import com.karnaclinic.repository.AppointmentRepository;
import com.karnaclinic.service.GoogleCalendarGateway.CalendarMeetingResult;
import com.karnaclinic.service.GoogleCalendarGateway.GoogleApiException;

/**
 * Regression tests for Google Meet recovery, unpaid guards, missing hangoutLink,
 * OAuth failure permanence, and preserving valid meeting links / payment status.
 */
@ExtendWith(MockitoExtension.class)
class GoogleMeetRecoveryAndGuardsTests {

    private static final String TEST_HMAC = "unit-test-meet-recovery-hmac-secret-32b!!";
    private static final String VALID_MEET_URL = "https://meet.google.com/rec-over-xyz";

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
        PlatformTransactionManager tx = mock(PlatformTransactionManager.class);
        lenient().when(tx.getTransaction(any())).thenReturn(new SimpleTransactionStatus());
        meetingAccessService = new MeetingAccessService(TEST_HMAC);
        meetingService = new MeetingService(
                appointmentRepository,
                googleOAuthService,
                calendarGateway,
                meetingAccessService,
                emailService,
                whatsAppService,
                tx);
    }

    private Appointment appt(String status, String paymentStatus, String meetingStatus) {
        return Appointment.builder()
                .id(77L)
                .appointmentId("KC-REC77")
                .doctorId(26L)
                .doctorName("Dr. Test")
                .appointmentDate(LocalDate.of(2027, 1, 10))
                .slot("1:30 PM")
                .status(status)
                .paymentStatus(paymentStatus)
                .meetingProvider(MeetingStatus.PROVIDER_GOOGLE_MEET)
                .meetingStatus(meetingStatus)
                .meetingAttempts(0)
                .build();
    }

    @Test
    void unpaidAppointment_neverTriggersMeetingGenerationOrAdminRetry() {
        Appointment unpaid = appt("PENDING_PAYMENT", "PENDING_PAYMENT", MeetingStatus.NOT_REQUIRED);
        when(appointmentRepository.findByIdForUpdate(77L)).thenReturn(Optional.of(unpaid));

        Appointment afterProvision = meetingService.provisionMeetingForAppointment(77L);
        assertEquals(MeetingStatus.NOT_REQUIRED, afterProvision.getMeetingStatus());
        verify(googleOAuthService, never()).getValidAccessToken();
        verify(calendarGateway, never()).createMeetEvent(any(), any());

        assertThrows(IllegalStateException.class, () -> meetingService.retryMeetingByAdmin(77L));
        verify(calendarGateway, never()).createMeetEvent(any(), any());
    }

    @Test
    void missingOAuthCredentials_marksFailedPermanentWithoutReversingPayment() {
        Appointment paid = appt("BOOKED", "SUCCESS", MeetingStatus.PENDING);
        when(appointmentRepository.findByIdForUpdate(77L)).thenReturn(Optional.of(paid));
        when(appointmentRepository.save(any(Appointment.class))).thenAnswer(inv -> inv.getArgument(0));
        when(googleOAuthService.getValidAccessToken()).thenThrow(new GoogleApiException(
                "GOOGLE_NOT_CONNECTED", "Clinic Google Calendar account is not connected.", false, false, null));

        Appointment result = meetingService.provisionMeetingForAppointment(77L);

        assertEquals("SUCCESS", result.getPaymentStatus());
        assertEquals("BOOKED", result.getStatus());
        assertEquals(MeetingStatus.FAILED_PERMANENT, result.getMeetingStatus());
        assertEquals("GOOGLE_NOT_CONNECTED", result.getMeetingErrorCode());
        assertNull(result.getMeetingNextAttemptAt());
        assertNull(result.getMeetingLink());
        verify(calendarGateway, never()).createMeetEvent(any(), any());
    }

    @Test
    void adminRetry_recoversFailedPermanentOnceGoogleIsConnectedAndPreservesRequestId() {
        Appointment stuck = appt("BOOKED", "SUCCESS", MeetingStatus.FAILED_PERMANENT);
        stuck.setMeetingAttempts(1);
        stuck.setMeetingErrorCode("GOOGLE_NOT_CONNECTED");
        stuck.setMeetingRequestId("kc-meet-KC-REC77");

        when(appointmentRepository.findByIdForUpdate(77L)).thenReturn(Optional.of(stuck));
        when(appointmentRepository.save(any(Appointment.class))).thenAnswer(inv -> inv.getArgument(0));
        when(googleOAuthService.getValidAccessToken()).thenReturn("fresh-token");
        when(calendarGateway.createMeetEvent(eq("fresh-token"), any()))
                .thenReturn(new CalendarMeetingResult("evt-recovered", VALID_MEET_URL));
        when(emailService.sendMeetingLinkReadyTracked(any())).thenReturn(true);
        when(whatsAppService.sendMeetingLinkReadyTracked(any())).thenReturn(true);

        Appointment recovered = meetingService.retryMeetingByAdmin(77L);

        assertEquals(MeetingStatus.READY, recovered.getMeetingStatus());
        assertEquals("evt-recovered", recovered.getGoogleEventId());
        assertEquals(VALID_MEET_URL, recovered.getMeetingLink());
        assertEquals("kc-meet-KC-REC77", recovered.getMeetingRequestId());
        assertNull(recovered.getMeetingErrorCode());
        assertEquals("SUCCESS", recovered.getPaymentStatus());
        verify(calendarGateway, times(1)).createMeetEvent(eq("fresh-token"), any());
    }

    @Test
    void adminRetry_preservesExistingValidMeetingUrlAndRejectsCancelled() {
        Appointment ready = appt("BOOKED", "SUCCESS", MeetingStatus.READY);
        ready.setGoogleEventId("evt-existing");
        ready.setMeetingLink(VALID_MEET_URL);
        when(appointmentRepository.findByIdForUpdate(77L)).thenReturn(Optional.of(ready));

        Appointment same = meetingService.retryMeetingByAdmin(77L);
        assertEquals(VALID_MEET_URL, same.getMeetingLink());
        assertEquals("evt-existing", same.getGoogleEventId());
        verify(calendarGateway, never()).createMeetEvent(any(), any());
        verify(calendarGateway, never()).updateMeetEvent(any(), any(), any());

        Appointment cancelled = appt("CANCELLED", "SUCCESS", MeetingStatus.CANCELLED);
        when(appointmentRepository.findByIdForUpdate(77L)).thenReturn(Optional.of(cancelled));
        assertThrows(IllegalStateException.class, () -> meetingService.retryMeetingByAdmin(77L));
    }

    @Test
    void missingHangoutLink_neverMarksMeetingReadyOrReversesPayment() {
        Appointment paid = appt("BOOKED", "SUCCESS", MeetingStatus.PENDING);
        when(appointmentRepository.findByIdForUpdate(77L)).thenReturn(Optional.of(paid));
        when(appointmentRepository.save(any(Appointment.class))).thenAnswer(inv -> inv.getArgument(0));
        when(googleOAuthService.getValidAccessToken()).thenReturn("token");
        when(calendarGateway.createMeetEvent(eq("token"), any()))
                .thenReturn(new CalendarMeetingResult("evt-no-link", null));

        Appointment result = meetingService.provisionMeetingForAppointment(77L);

        assertEquals(MeetingStatus.FAILED_PERMANENT, result.getMeetingStatus());
        assertEquals("INVALID_MEET_URL", result.getMeetingErrorCode());
        assertNull(result.getMeetingLink());
        assertEquals("SUCCESS", result.getPaymentStatus());
        assertEquals("BOOKED", result.getStatus());
        verify(emailService, never()).sendMeetingLinkReadyTracked(any());
        verify(whatsAppService, never()).sendMeetingLinkReadyTracked(any());
    }

    @Test
    void transientFailure_respectsBoundedRetryAndExhaustsToPermanent() {
        Appointment paid = appt("BOOKED", "SUCCESS", MeetingStatus.PENDING);
        when(appointmentRepository.findByIdForUpdate(77L)).thenReturn(Optional.of(paid));
        when(appointmentRepository.save(any(Appointment.class))).thenAnswer(inv -> inv.getArgument(0));
        when(googleOAuthService.getValidAccessToken()).thenReturn("token");
        when(calendarGateway.createMeetEvent(eq("token"), any()))
                .thenThrow(new GoogleApiException("GOOGLE_CALENDAR_HTTP_503", "Unavailable", true, false, null));

        for (int i = 1; i < MeetingService.MAX_ATTEMPTS; i++) {
            Appointment attemptResult = meetingService.provisionMeetingForAppointment(77L);
            assertEquals(MeetingStatus.FAILED, attemptResult.getMeetingStatus());
            assertNotNull(attemptResult.getMeetingNextAttemptAt());
            assertEquals("SUCCESS", attemptResult.getPaymentStatus());
            assertFalse(attemptResult.getMeetingStatus().equals(MeetingStatus.READY));
        }

        Appointment exhausted = meetingService.provisionMeetingForAppointment(77L);
        assertEquals(MeetingStatus.FAILED_PERMANENT, exhausted.getMeetingStatus());
        assertNull(exhausted.getMeetingNextAttemptAt());
        assertEquals("SUCCESS", exhausted.getPaymentStatus());
    }
}
