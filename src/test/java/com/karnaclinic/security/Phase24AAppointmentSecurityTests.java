package com.karnaclinic.security;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.time.LocalDate;
import java.util.Map;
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
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.SimpleTransactionStatus;

import com.karnaclinic.controller.AppointmentController;
import com.karnaclinic.dto.AppointmentCreateRequestDTO;
import com.karnaclinic.dto.AppointmentSummaryDTO;
import com.karnaclinic.entity.Appointment;
import com.karnaclinic.entity.Doctor;
import com.karnaclinic.entity.MeetingStatus;
import com.karnaclinic.repository.AppointmentRepository;
import com.karnaclinic.repository.DoctorRepository;
import com.karnaclinic.service.AppointmentService;
import com.karnaclinic.service.EmailService;
import com.karnaclinic.service.MeetingAccessService;
import com.karnaclinic.service.MeetingService;
import com.karnaclinic.service.WhatsAppService;

/**
 * Phase 2.4A mandatory regression tests closing:
 * <ul>
 *   <li>P23-CRIT-01: Anonymous appointment ID / order ID reuse &amp; unauthorized token issuance.</li>
 *   <li>P23-CRIT-02: Missing, nonexistent, inactive, or unavailable doctor treated as zero-fee.</li>
 * </ul>
 * Uses strictly synthetic test data and mocks — zero DB connections or real credentials.
 */
@ExtendWith(MockitoExtension.class)
class Phase24AAppointmentSecurityTests {

    private static final String TEST_HMAC_SECRET = "phase24a-test-hmac-secret-not-for-prod-999";

    @Mock
    private AppointmentRepository appointmentRepository;
    @Mock
    private DoctorRepository doctorRepository;
    @Mock
    private EmailService emailService;
    @Mock
    private WhatsAppService whatsAppService;
    @Mock
    private MeetingService meetingService;

    private MeetingAccessService meetingAccessService;
    private AppointmentService appointmentService;
    private AppointmentController appointmentController;

    @BeforeEach
    void setUp() {
        PlatformTransactionManager txManager = mock(PlatformTransactionManager.class);
        lenient().when(txManager.getTransaction(any())).thenReturn(new SimpleTransactionStatus());
        meetingAccessService = new MeetingAccessService(TEST_HMAC_SECRET);
        appointmentService = new AppointmentService(
                appointmentRepository,
                emailService,
                whatsAppService,
                meetingService,
                meetingAccessService,
                doctorRepository,
                txManager);
        appointmentController = new AppointmentController(appointmentService, meetingAccessService);
    }

    private AppointmentCreateRequestDTO validBookingRequest(Long doctorId) {
        return AppointmentCreateRequestDTO.builder()
                .fullName("Test Patient")
                .age(30)
                .phone("9000000022")
                .email("patient@example.test")
                .issue("Follow-up")
                .appointmentDate(LocalDate.of(2027, 3, 15))
                .slot("10:00 AM")
                .consent(true)
                .doctorId(doctorId)
                .build();
    }

    private Doctor activePaidDoctor(Long id, double fee) {
        return Doctor.builder()
                .id(id)
                .fullName("Dr. Paid")
                .specialization("Cardiology")
                .active(true)
                .available(true)
                .consultationFee(fee)
                .build();
    }

    // =========================================================================
    // P23-CRIT-01: Reject ID/Order/Payment/Meeting Spoofing & Token Theft
    // =========================================================================

    @Test
    void create_rejectsFabricatedAppointmentId() {
        AppointmentCreateRequestDTO req = validBookingRequest(1L);
        req.setAppointmentId("KC-FAKE-1234");

        ResponseEntity<?> resp = appointmentController.createAppointment(req);
        assertEquals(HttpStatus.BAD_REQUEST, resp.getStatusCode());
        verify(appointmentRepository, never()).save(any());
        verify(meetingService, never()).enqueueMeetingCreation(any());
        verify(emailService, never()).sendAppointmentConfirmation(any());
    }

    @Test
    void create_rejectsExistingNumericAppointmentIdAndNeverMintsToken() {
        AppointmentCreateRequestDTO req = validBookingRequest(1L);
        req.setId(42L);
        req.setEmail("attacker@example.test");

        ResponseEntity<?> resp = appointmentController.createAppointment(req);
        assertEquals(HttpStatus.BAD_REQUEST, resp.getStatusCode());
        assertFalse(String.valueOf(resp.getBody()).contains("meetingAccessToken"));
        verify(appointmentRepository, never()).findByIdForUpdate(any());
        verify(appointmentRepository, never()).save(any());
        verify(meetingService, never()).enqueueMeetingCreation(any());
    }

    @Test
    void create_rejectsReusedRazorpayOrderId() {
        AppointmentCreateRequestDTO req = validBookingRequest(1L);
        req.setRazorpayOrderId("order_victim_123");

        ResponseEntity<?> resp = appointmentController.createAppointment(req);
        assertEquals(HttpStatus.BAD_REQUEST, resp.getStatusCode());
        verify(appointmentRepository, never()).findByRazorpayOrderIdForUpdate(anyString());
        verify(appointmentRepository, never()).save(any());
        verify(meetingService, never()).enqueueMeetingCreation(any());
    }

    @Test
    void create_rejectsClientSuppliedPaymentSuccess() {
        AppointmentCreateRequestDTO req = validBookingRequest(1L);
        req.setPaymentStatus("SUCCESS");
        req.setStatus("BOOKED");

        ResponseEntity<?> resp = appointmentController.createAppointment(req);
        assertEquals(HttpStatus.BAD_REQUEST, resp.getStatusCode());
        verify(appointmentRepository, never()).save(any());
        verify(meetingService, never()).enqueueMeetingCreation(any());
        verify(whatsAppService, never()).sendAppointmentConfirmation(any());
    }

    @Test
    void create_rejectsClientSuppliedMeetingAccessTokenOrMeetingFields() {
        AppointmentCreateRequestDTO withToken = validBookingRequest(1L);
        withToken.setMeetingAccessToken("forged.token");
        assertEquals(HttpStatus.BAD_REQUEST, appointmentController.createAppointment(withToken).getStatusCode());

        AppointmentCreateRequestDTO withLink = validBookingRequest(1L);
        withLink.setMeetingLink("https://meet.google.com/fake-room");
        assertEquals(HttpStatus.BAD_REQUEST, appointmentController.createAppointment(withLink).getStatusCode());

        AppointmentCreateRequestDTO withStatus = validBookingRequest(1L);
        withStatus.setMeetingStatus(MeetingStatus.READY);
        assertEquals(HttpStatus.BAD_REQUEST, appointmentController.createAppointment(withStatus).getStatusCode());

        verify(appointmentRepository, never()).save(any());
        verify(meetingService, never()).enqueueMeetingCreation(any());
    }

    @Test
    void attachReports_legacyEndpointRetiredWith410ToPreventFilenameInjection() {
        // Phase 2.7 / P23-HIGH-01: unvalidated client-supplied filename attachment is retired.
        // Ownership-enforced direct upload tests live in Phase27MedicalReportStorageTests.
        assertEquals(HttpStatus.GONE,
                appointmentController.attachMedicalReportsRetired(77L).getStatusCode());
        assertEquals(HttpStatus.GONE,
                appointmentController.uploadMedicalReportsRetired().getStatusCode());
    }

    // =========================================================================
    // P23-CRIT-02: Fail-Closed Doctor Validation & Authoritative Fee
    // =========================================================================

    @Test
    void create_rejectsNullDoctorIdWithoutCreatingMeetingOrNotifications() {
        AppointmentCreateRequestDTO req = validBookingRequest(null);
        ResponseEntity<?> resp = appointmentController.createAppointment(req);

        assertEquals(HttpStatus.BAD_REQUEST, resp.getStatusCode());
        verify(appointmentRepository, never()).save(any());
        verify(meetingService, never()).enqueueMeetingCreation(any());
        verify(meetingService, never()).provisionMeetingForAppointment(any());
        verify(emailService, never()).sendAppointmentConfirmation(any());
        verify(whatsAppService, never()).sendAppointmentConfirmation(any());
    }

    @Test
    void create_rejectsNonexistentDoctorIdWithoutCreatingMeetingOrNotifications() {
        when(doctorRepository.findById(999999L)).thenReturn(Optional.empty());

        AppointmentCreateRequestDTO req = validBookingRequest(999999L);
        ResponseEntity<?> resp = appointmentController.createAppointment(req);

        assertEquals(HttpStatus.BAD_REQUEST, resp.getStatusCode());
        verify(appointmentRepository, never()).save(any());
        verify(meetingService, never()).enqueueMeetingCreation(any());
        verify(emailService, never()).sendAppointmentConfirmation(any());
        verify(whatsAppService, never()).sendAppointmentConfirmation(any());
    }

    @Test
    void create_rejectsInactiveOrUnavailableDoctor() {
        Doctor inactive = Doctor.builder()
                .id(2L).fullName("Dr. Inactive").active(false).available(true).consultationFee(0.0).build();
        Doctor unavailable = Doctor.builder()
                .id(3L).fullName("Dr. Away").active(true).available(false).consultationFee(0.0).build();
        when(doctorRepository.findById(2L)).thenReturn(Optional.of(inactive));
        when(doctorRepository.findById(3L)).thenReturn(Optional.of(unavailable));

        assertEquals(HttpStatus.BAD_REQUEST, appointmentController.createAppointment(validBookingRequest(2L)).getStatusCode());
        assertEquals(HttpStatus.BAD_REQUEST, appointmentController.createAppointment(validBookingRequest(3L)).getStatusCode());

        verify(appointmentRepository, never()).save(any());
        verify(meetingService, never()).enqueueMeetingCreation(any());
        verify(emailService, never()).sendAppointmentConfirmation(any());
        verify(whatsAppService, never()).sendAppointmentConfirmation(any());
    }

    @Test
    void create_validPaidAppointmentCreatesServerIdPendingPaymentAndNoPrematureMeeting() {
        Doctor paidDoc = activePaidDoctor(5L, 500.0);
        when(doctorRepository.findById(5L)).thenReturn(Optional.of(paidDoc));
        when(doctorRepository.findByIdForUpdate(5L)).thenReturn(Optional.of(paidDoc));
        when(appointmentRepository.save(any(Appointment.class))).thenAnswer(inv -> {
            Appointment a = inv.getArgument(0);
            a.setId(101L);
            return a;
        });

        ResponseEntity<?> resp = appointmentController.createAppointment(validBookingRequest(5L));
        assertEquals(HttpStatus.OK, resp.getStatusCode());

        AppointmentSummaryDTO dto = (AppointmentSummaryDTO) resp.getBody();
        assertNotNull(dto);
        assertTrue(dto.getAppointmentId().startsWith("KC-"));
        assertEquals("PENDING_PAYMENT", dto.getPaymentStatus());
        assertEquals("PENDING_PAYMENT", dto.getStatus());
        assertEquals(500, dto.getPaymentAmount());
        assertEquals("Dr. Paid", dto.getDoctorName());
        assertNotNull(dto.getMeetingAccessToken());
        assertNull(dto.getMeetingStatus() == null ? null : (dto.isCanJoinMeeting() ? "JOIN" : null));
        verify(meetingService, never()).enqueueMeetingCreation(any());
        verify(meetingService, never()).provisionMeetingForAppointment(any());
    }

    @Test
    void create_validZeroFeeAppointmentAllowedForActiveAvailableDoctor() {
        Doctor freeDoc = Doctor.builder()
                .id(6L).fullName("Dr. Camp").specialization("General").active(true).available(true).consultationFee(0.0).build();
        when(doctorRepository.findById(6L)).thenReturn(Optional.of(freeDoc));
        when(doctorRepository.findByIdForUpdate(6L)).thenReturn(Optional.of(freeDoc));
        when(appointmentRepository.save(any(Appointment.class))).thenAnswer(inv -> {
            Appointment a = inv.getArgument(0);
            if (a.getId() == null) {
                a.setId(102L);
            }
            return a;
        });
        when(meetingService.provisionMeetingForAppointment(102L)).thenAnswer(inv -> Appointment.builder()
                .id(102L)
                .appointmentId("KC-FREE102")
                .paymentStatus("NOT_REQUIRED")
                .status("BOOKED")
                .meetingStatus(MeetingStatus.READY)
                .meetingLink("https://meet.google.com/free-room-ok")
                .confirmationSent(true)
                .build());

        ResponseEntity<?> resp = appointmentController.createAppointment(validBookingRequest(6L));
        assertEquals(HttpStatus.OK, resp.getStatusCode());

        AppointmentSummaryDTO dto = (AppointmentSummaryDTO) resp.getBody();
        assertNotNull(dto);
        assertEquals("NOT_REQUIRED", dto.getPaymentStatus());
        assertEquals("BOOKED", dto.getStatus());
        assertTrue(dto.isCanJoinMeeting());
        verify(meetingService, times(1)).enqueueMeetingCreation(any());
        verify(meetingService, times(1)).provisionMeetingForAppointment(102L);
    }

    @Test
    void concurrency_duplicatePaymentFinalizationEnqueuesMeetingOnlyOnce() throws Exception {
        Appointment pending = Appointment.builder()
                .id(200L)
                .appointmentId("KC-RACE200")
                .doctorId(5L)
                .paymentAmount(500)
                .paymentStatus("PENDING_PAYMENT")
                .razorpayOrderId("order_race_200")
                .status("PENDING_PAYMENT")
                .build();

        Object lock = new Object();
        AtomicInteger provisionCount = new AtomicInteger(0);
        when(appointmentRepository.findByRazorpayOrderIdForUpdate("order_race_200"))
                .thenAnswer(inv -> Optional.of(pending));
        when(appointmentRepository.save(any(Appointment.class)))
                .thenAnswer(inv -> inv.getArgument(0));
        when(meetingService.provisionMeetingForAppointment(200L)).thenAnswer(inv -> {
            provisionCount.incrementAndGet();
            pending.setMeetingStatus(MeetingStatus.READY);
            pending.setMeetingLink("https://meet.google.com/race-safe-room");
            return pending;
        });

        ExecutorService pool = Executors.newFixedThreadPool(2);
        CountDownLatch start = new CountDownLatch(1);
        Future<Appointment> f1 = pool.submit(() -> {
            start.await();
            synchronized (lock) {
                return appointmentService.markPaymentSuccessful("order_race_200", "pay_1");
            }
        });
        Future<Appointment> f2 = pool.submit(() -> {
            start.await();
            synchronized (lock) {
                return appointmentService.markPaymentSuccessful("order_race_200", "pay_1");
            }
        });
        start.countDown();
        f1.get();
        f2.get();
        pool.shutdown();

        assertEquals(1, provisionCount.get());
        verify(meetingService, times(1)).enqueueMeetingCreation(any());
    }
}
