package com.karnaclinic.security;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.lang.reflect.Method;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.locks.ReentrantLock;

import org.json.JSONObject;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.SimpleTransactionStatus;

import com.karnaclinic.controller.AppointmentController;
import com.karnaclinic.controller.MeetingController;
import com.karnaclinic.controller.PaymentController;
import com.karnaclinic.dto.AppointmentCreateRequestDTO;
import com.karnaclinic.dto.PaymentOrderRequestDTO;
import com.karnaclinic.dto.RescheduleRequestDTO;
import com.karnaclinic.entity.Appointment;
import com.karnaclinic.entity.Doctor;
import com.karnaclinic.entity.MeetingStatus;
import com.karnaclinic.repository.AppointmentRepository;
import com.karnaclinic.repository.DoctorRepository;
import com.karnaclinic.service.AppointmentService;
import com.karnaclinic.service.EmailService;
import com.karnaclinic.service.GoogleCalendarGateway;
import com.karnaclinic.service.GoogleCalendarGateway.CalendarMeetingResult;
import com.karnaclinic.service.GoogleOAuthService;
import com.karnaclinic.service.MeetingAccessService;
import com.karnaclinic.service.MeetingService;
import com.karnaclinic.service.RazorpayService;
import com.karnaclinic.service.WhatsAppService;
import com.razorpay.Order;

import jakarta.validation.Validation;
import jakarta.validation.Validator;

/**
 * Phase 2.6A.1 regression tests closing review findings:
 * <ul>
 *   <li>P26R-HIGH-01: Reschedule &amp; status-reopen validation, transitions, and concurrency.</li>
 *   <li>P26R-HIGH-02: Razorpay ambiguous-order reconciliation, 4xx classification, uniqueness catch.</li>
 *   <li>P26R-MED-01: {@code getAvailableSlots} rejects inactive/unavailable/missing doctors.</li>
 *   <li>P26R-LOW-01: Phone regex rejects non-digit separator strings.</li>
 * </ul>
 */
@ExtendWith(MockitoExtension.class)
class Phase26A1ReviewCorrectionTests {

    private static final String TEST_HMAC = "phase26a1-test-hmac-secret-not-for-prod-1";
    // 2026-12-24 10:15 AM IST (04:45 UTC)
    private static final Clock FIXED_CLOCK = Clock.fixed(Instant.parse("2026-12-24T04:45:00Z"), ZoneOffset.UTC);

    @Mock
    private AppointmentRepository appointmentRepository;
    @Mock
    private DoctorRepository doctorRepository;
    @Mock
    private EmailService emailService;
    @Mock
    private WhatsAppService whatsAppService;
    @Mock
    private GoogleOAuthService googleOAuthService;
    @Mock
    private GoogleCalendarGateway calendarGateway;

    private PlatformTransactionManager lockedTxManager;
    private MeetingAccessService meetingAccessService;
    private MeetingService meetingService;
    private AppointmentService appointmentService;
    private Validator validator;

    @BeforeEach
    void setUp() {
        ReentrantLock rowLock = new ReentrantLock();
        lockedTxManager = mock(PlatformTransactionManager.class);
        lenient().when(lockedTxManager.getTransaction(any())).thenAnswer(inv -> {
            rowLock.lock();
            return new SimpleTransactionStatus();
        });
        lenient().doAnswer(inv -> {
            if (rowLock.isHeldByCurrentThread()) {
                rowLock.unlock();
            }
            return null;
        }).when(lockedTxManager).commit(any());
        lenient().doAnswer(inv -> {
            if (rowLock.isHeldByCurrentThread()) {
                rowLock.unlock();
            }
            return null;
        }).when(lockedTxManager).rollback(any());

        meetingAccessService = new MeetingAccessService(TEST_HMAC);
        meetingService = new MeetingService(
                appointmentRepository,
                doctorRepository,
                googleOAuthService,
                calendarGateway,
                meetingAccessService,
                emailService,
                whatsAppService,
                lockedTxManager,
                FIXED_CLOCK);
        appointmentService = buildAppointmentService();
        validator = Validation.buildDefaultValidatorFactory().getValidator();
    }

    private AppointmentService buildAppointmentService() {
        try {
            var ctor = AppointmentService.class.getDeclaredConstructor(
                    AppointmentRepository.class,
                    EmailService.class,
                    WhatsAppService.class,
                    MeetingService.class,
                    MeetingAccessService.class,
                    DoctorRepository.class,
                    PlatformTransactionManager.class,
                    Clock.class);
            ctor.setAccessible(true);
            return ctor.newInstance(
                    appointmentRepository,
                    emailService,
                    whatsAppService,
                    meetingService,
                    meetingAccessService,
                    doctorRepository,
                    lockedTxManager,
                    FIXED_CLOCK);
        } catch (Exception ex) {
            throw new RuntimeException(ex);
        }
    }

    private Doctor activeDoctor(Long id, double fee) {
        return Doctor.builder()
                .id(id).fullName("Dr. Test").active(true).available(true).consultationFee(fee).build();
    }

    private Appointment bookedAppt(Long id, String ref, Long doctorId, LocalDate date, String slot) {
        return Appointment.builder()
                .id(id)
                .appointmentId(ref)
                .doctorId(doctorId)
                .doctorName("Dr. Test")
                .appointmentDate(date)
                .slot(slot)
                .status("BOOKED")
                .paymentStatus("SUCCESS")
                .paymentAmount(500)
                .googleEventId("evt-" + id)
                .meetingStatus(MeetingStatus.READY)
                .meetingLink("https://meet.google.com/valid-room-id")
                .razorpayOrderStatus("NONE")
                .build();
    }

    private Order fakeOrder(String id, String receipt, long amountPaise, String currency) {
        try {
            JSONObject json = new JSONObject();
            json.put("id", id);
            json.put("receipt", receipt);
            json.put("amount", amountPaise);
            json.put("currency", currency);
            return new Order(json);
        } catch (Exception ex) {
            throw new RuntimeException(ex);
        }
    }

    // =========================================================================
    // P26R-HIGH-01: Reschedule & Status-Update Integrity
    // =========================================================================

    @Test
    void reschedule_rejectsPastDateInvalidSlotAndDuplicateSlot() {
        LocalDate future = LocalDate.of(2027, 2, 1);
        Appointment appt = bookedAppt(1L, "KC-R1", 5L, future, "10:00 AM");
        Doctor doc = activeDoctor(5L, 500.0);

        // Past date and invalid slot fail before DB or Google Calendar touch
        assertThrows(IllegalArgumentException.class,
                () -> meetingService.rescheduleMeeting(1L, LocalDate.of(2026, 12, 1), "10:00 AM"));
        assertThrows(IllegalArgumentException.class,
                () -> meetingService.rescheduleMeeting(1L, future, "2:47 AM"));

        // Duplicate slot owned by another appointment -> 409 Conflict (no Google call!)
        when(appointmentRepository.findById(1L)).thenReturn(Optional.of(appt));
        when(appointmentRepository.findByIdForUpdate(1L)).thenReturn(Optional.of(appt));
        when(doctorRepository.findByIdForUpdate(5L)).thenReturn(Optional.of(doc));
        when(appointmentRepository.existsActiveBookingForSlotExcludingId(
                eq(5L), eq(future), eq("11:00 AM"), eq(AppointmentService.SLOT_BLOCKING_STATUSES), eq(1L)))
                .thenReturn(true);

        assertThrows(IllegalStateException.class,
                () -> meetingService.rescheduleMeeting(1L, future, "11:00 AM"));
        verify(calendarGateway, never()).updateMeetEvent(any(), any(), any());
    }

    @Test
    void reschedule_concurrentRequestsAllowOnlyOneBookingToClaimSlot() throws Exception {
        LocalDate target = LocalDate.of(2027, 2, 10);
        Doctor doc = activeDoctor(5L, 500.0);
        Appointment a1 = bookedAppt(1L, "KC-A1", 5L, target, "10:00 AM");
        Appointment a2 = bookedAppt(2L, "KC-A2", 5L, target, "10:30 AM");

        AtomicBoolean claimed12 = new AtomicBoolean(false);
        when(appointmentRepository.findById(1L)).thenReturn(Optional.of(a1));
        when(appointmentRepository.findById(2L)).thenReturn(Optional.of(a2));
        when(appointmentRepository.findByIdForUpdate(1L)).thenReturn(Optional.of(a1));
        when(appointmentRepository.findByIdForUpdate(2L)).thenReturn(Optional.of(a2));
        when(doctorRepository.findByIdForUpdate(5L)).thenReturn(Optional.of(doc));
        when(appointmentRepository.existsActiveBookingForSlotExcludingId(
                eq(5L), eq(target), eq("12:00 PM"), eq(AppointmentService.SLOT_BLOCKING_STATUSES), any()))
                .thenAnswer(inv -> claimed12.get());
        when(appointmentRepository.save(any(Appointment.class))).thenAnswer(inv -> {
            Appointment saved = inv.getArgument(0);
            if ("12:00 PM".equals(saved.getSlot())) {
                claimed12.set(true);
            }
            return saved;
        });
        when(googleOAuthService.getValidAccessToken()).thenReturn("tok");
        when(calendarGateway.updateMeetEvent(eq("tok"), any(), any()))
                .thenReturn(new CalendarMeetingResult("evt-ok", "https://meet.google.com/valid-room-id"));

        ExecutorService pool = Executors.newFixedThreadPool(2);
        CountDownLatch start = new CountDownLatch(1);
        Future<Boolean> f1 = pool.submit(() -> {
            start.await();
            try {
                meetingService.rescheduleMeeting(1L, target, "12:00 PM");
                return true;
            } catch (IllegalStateException ex) {
                return false;
            }
        });
        Future<Boolean> f2 = pool.submit(() -> {
            start.await();
            try {
                meetingService.rescheduleMeeting(2L, target, "12:00 PM");
                return true;
            } catch (IllegalStateException ex) {
                return false;
            }
        });
        start.countDown();
        boolean r1 = f1.get();
        boolean r2 = f2.get();
        pool.shutdown();

        assertTrue(r1 ^ r2, "Exactly one concurrent reschedule must win the slot");
    }

    @Test
    void statusUpdate_enforcesAllowlistTransitionsReopenConflictAndCancellation() {
        LocalDate future = LocalDate.of(2027, 2, 1);
        Doctor doc = activeDoctor(5L, 500.0);
        AppointmentController controller = new AppointmentController(appointmentService, meetingAccessService);

        // Unknown status -> 400
        assertEquals(HttpStatus.BAD_REQUEST, controller.updateStatus(1L, "HACKED").getStatusCode());

        // CANCELLED -> COMPLETED rejected (409)
        Appointment cancelled = bookedAppt(1L, "KC-C1", 5L, future, "10:00 AM");
        cancelled.setStatus("CANCELLED");
        when(appointmentRepository.findById(1L)).thenReturn(Optional.of(cancelled));
        when(appointmentRepository.findByIdForUpdate(1L)).thenReturn(Optional.of(cancelled));
        when(doctorRepository.findByIdForUpdate(5L)).thenReturn(Optional.of(doc));
        assertEquals(HttpStatus.CONFLICT, controller.updateStatus(1L, "COMPLETED").getStatusCode());

        // CANCELLED -> BOOKED when another patient owns slot -> 409
        when(appointmentRepository.existsActiveBookingForSlotExcludingId(
                eq(5L), eq(future), eq("10:00 AM"), eq(AppointmentService.SLOT_BLOCKING_STATUSES), eq(1L)))
                .thenReturn(true);
        assertEquals(HttpStatus.CONFLICT, controller.updateStatus(1L, "BOOKED").getStatusCode());

        // Valid BOOKED -> CANCELLED succeeds
        Appointment booked = bookedAppt(2L, "KC-B2", 5L, future, "11:00 AM");
        when(appointmentRepository.findByIdForUpdate(2L)).thenReturn(Optional.of(booked));
        when(appointmentRepository.findById(2L)).thenReturn(Optional.of(booked));
        when(appointmentRepository.save(any())).thenAnswer(inv -> inv.getArgument(0));
        when(googleOAuthService.getValidAccessToken()).thenReturn("tok");
        ResponseEntity<?> cancelResp = controller.updateStatus(2L, "CANCELLED");
        assertEquals(HttpStatus.OK, cancelResp.getStatusCode());
        assertEquals("CANCELLED", booked.getStatus());
    }

    @Test
    void rescheduleController_mapsSlotConflictTo409() {
        Appointment appt = bookedAppt(3L, "KC-R3", 5L, LocalDate.of(2027, 2, 1), "10:00 AM");
        when(appointmentRepository.findById(3L)).thenReturn(Optional.of(appt));
        when(appointmentRepository.findByIdForUpdate(3L)).thenReturn(Optional.of(appt));
        when(doctorRepository.findByIdForUpdate(5L)).thenReturn(Optional.of(activeDoctor(5L, 500.0)));
        when(appointmentRepository.existsActiveBookingForSlotExcludingId(any(), any(), any(), any(), eq(3L)))
                .thenReturn(true);

        MeetingAccessService adminAccess = new MeetingAccessService(TEST_HMAC) {
            @Override
            public boolean isAuthenticatedOwnerOrAdmin(Appointment a) {
                return true;
            }
        };
        MeetingController controller = new MeetingController(appointmentService, adminAccess, meetingService);
        RescheduleRequestDTO req = new RescheduleRequestDTO();
        req.setAppointmentDate(LocalDate.of(2027, 2, 1));
        req.setSlot("11:00 AM");
        assertEquals(HttpStatus.CONFLICT, controller.reschedule(3L, req).getStatusCode());
    }

    // =========================================================================
    // P26R-HIGH-02: Razorpay Ambiguous-Order Reconciliation & Uniqueness Catch
    // =========================================================================

    @Test
    void razorpayReconcile_recoversSingleMatchResetsZeroAndRejectsMultiple() throws Exception {
        Appointment ambiguous = bookedAppt(10L, "KC-AMB1", 5L, LocalDate.of(2027, 2, 1), "10:00 AM");
        ambiguous.setPaymentStatus("PENDING_PAYMENT");
        ambiguous.setStatus("PENDING_PAYMENT");
        ambiguous.setRazorpayOrderId(null);
        ambiguous.setRazorpayOrderStatus("AMBIGUOUS");

        when(appointmentRepository.findByAppointmentIdForUpdate("KC-AMB1")).thenReturn(Optional.of(ambiguous));
        when(appointmentRepository.findByRazorpayOrderId("order_rec_1")).thenReturn(Optional.empty());
        when(appointmentRepository.save(any())).thenAnswer(inv -> inv.getArgument(0));
        when(doctorRepository.findById(5L)).thenReturn(Optional.of(activeDoctor(5L, 500.0)));

        // Case 1: Exactly 1 matching order -> recovers CREATED (does NOT mark payment SUCCESS!)
        RazorpayService recoverSvc = new RazorpayService(appointmentRepository, appointmentService, lockedTxManager) {
            @Override
            protected List<Order> findProviderOrdersByReceipt(String appointmentRef) {
                return List.of(fakeOrder("order_rec_1", "KC-AMB1", 50000L, "INR"));
            }
        };
        ReflectionTestUtils.setField(recoverSvc, "keyId", "rzp_test");
        Map<String, Object> rec = recoverSvc.reconcileOrderByReceipt("KC-AMB1");
        assertEquals("RECOVERED_EXISTING_ORDER", rec.get("action"));
        assertEquals("order_rec_1", ambiguous.getRazorpayOrderId());
        assertEquals("CREATED", ambiguous.getRazorpayOrderStatus());
        assertEquals("PENDING_PAYMENT", ambiguous.getPaymentStatus()); // Order ≠ proof of payment!

        // Case 2: 0 matching orders -> resets to NONE for safe retry
        ambiguous.setRazorpayOrderId(null);
        ambiguous.setRazorpayOrderStatus("AMBIGUOUS");
        RazorpayService resetSvc = new RazorpayService(appointmentRepository, appointmentService, lockedTxManager) {
            @Override
            protected List<Order> findProviderOrdersByReceipt(String appointmentRef) {
                return List.of();
            }
        };
        Map<String, Object> cleared = resetSvc.reconcileOrderByReceipt("KC-AMB1");
        assertEquals("RESET_FOR_RETRY", cleared.get("action"));
        assertEquals("NONE", ambiguous.getRazorpayOrderStatus());

        // Case 3: Multiple matches -> stays AMBIGUOUS and throws conflict
        ambiguous.setRazorpayOrderStatus("AMBIGUOUS");
        RazorpayService multiSvc = new RazorpayService(appointmentRepository, appointmentService, lockedTxManager) {
            @Override
            protected List<Order> findProviderOrdersByReceipt(String appointmentRef) {
                return List.of(
                        fakeOrder("order_1", "KC-AMB1", 50000L, "INR"),
                        fakeOrder("order_2", "KC-AMB1", 50000L, "INR"));
            }
        };
        assertThrows(IllegalStateException.class, () -> multiSvc.reconcileOrderByReceipt("KC-AMB1"));
        assertEquals("AMBIGUOUS", ambiguous.getRazorpayOrderStatus());
    }

    @Test
    void razorpay_definite4xxResetsNoneAndUniqueViolationReturns409AndEndpointAdminOnly() throws Exception {
        Appointment appt = bookedAppt(11L, "KC-4XX", 5L, LocalDate.of(2027, 2, 1), "10:00 AM");
        appt.setPaymentStatus("PENDING_PAYMENT");
        appt.setStatus("PENDING_PAYMENT");
        appt.setRazorpayOrderId(null);
        appt.setRazorpayOrderStatus("NONE");

        when(appointmentRepository.findByAppointmentIdForUpdate("KC-4XX")).thenReturn(Optional.of(appt));
        when(appointmentRepository.save(any())).thenAnswer(inv -> inv.getArgument(0));
        when(doctorRepository.findById(5L)).thenReturn(Optional.of(activeDoctor(5L, 500.0)));

        RazorpayService badReqSvc = new RazorpayService(appointmentRepository, appointmentService, lockedTxManager) {
            @Override
            protected String createProviderOrder(int authoritativeAmountInr, String appointmentRef) {
                throw new RuntimeException("BAD_REQUEST_ERROR: invalid parameter");
            }
        };
        PaymentOrderRequestDTO req = new PaymentOrderRequestDTO();
        req.setAppointmentId("KC-4XX");
        assertThrows(RuntimeException.class, () -> badReqSvc.createOrder(req));
        assertEquals("NONE", appt.getRazorpayOrderStatus());

        // Phase 3 unique-index collision -> controlled IllegalStateException (HTTP 409)
        Appointment dupTarget = bookedAppt(12L, "KC-DUP", 5L, LocalDate.of(2027, 2, 1), "11:00 AM");
        dupTarget.setPaymentStatus("PENDING_PAYMENT");
        dupTarget.setStatus("PENDING_PAYMENT");
        dupTarget.setRazorpayOrderId(null);
        dupTarget.setRazorpayOrderStatus("NONE");
        when(appointmentRepository.findByAppointmentIdForUpdate("KC-DUP")).thenReturn(Optional.of(dupTarget));
        when(appointmentRepository.findByRazorpayOrderId("order_race")).thenReturn(Optional.empty());
        when(appointmentRepository.save(any())).thenAnswer(inv -> {
            Appointment a = inv.getArgument(0);
            if ("order_race".equals(a.getRazorpayOrderId())) {
                // Simulate PostgreSQL rolling back the failed INSERT/UPDATE transaction.
                a.setRazorpayOrderId(null);
                throw new DataIntegrityViolationException("duplicate key ux_appointments_razorpay_order_id");
            }
            return a;
        });

        RazorpayService dupSvc = new RazorpayService(appointmentRepository, appointmentService, lockedTxManager) {
            @Override
            protected String createProviderOrder(int authoritativeAmountInr, String appointmentRef) {
                return "order_race";
            }
        };
        PaymentOrderRequestDTO dupReq = new PaymentOrderRequestDTO();
        dupReq.setAppointmentId("KC-DUP");
        PaymentController controller = new PaymentController(dupSvc);
        assertEquals(HttpStatus.CONFLICT, controller.createOrder(dupReq).getStatusCode());
        assertNull(dupTarget.getRazorpayOrderId());

        // Verify reconcile endpoint requires ROLE_ADMIN
        Method reconcile = PaymentController.class.getMethod("reconcileOrder", String.class);
        assertEquals("hasRole('ADMIN')", reconcile.getAnnotation(PreAuthorize.class).value());
    }

    // =========================================================================
    // P26R-MED-01 & P26R-LOW-01: getAvailableSlots Doctor Check & Phone Regex
    // =========================================================================

    @Test
    void availableSlots_returnsEmptyForInactiveUnavailableOrMissingDoctor() {
        LocalDate future = LocalDate.of(2027, 2, 1);
        Doctor inactive = Doctor.builder().id(1L).active(false).available(true).consultationFee(500.0).build();
        Doctor unavailable = Doctor.builder().id(2L).active(true).available(false).consultationFee(500.0).build();
        when(doctorRepository.findById(1L)).thenReturn(Optional.of(inactive));
        when(doctorRepository.findById(2L)).thenReturn(Optional.of(unavailable));
        when(doctorRepository.findById(999L)).thenReturn(Optional.empty());

        assertTrue(appointmentService.getAvailableSlots(1L, future).isEmpty());
        assertTrue(appointmentService.getAvailableSlots(2L, future).isEmpty());
        assertTrue(appointmentService.getAvailableSlots(999L, future).isEmpty());
        verify(appointmentRepository, never()).findByDoctorIdAndAppointmentDateAndStatusIn(any(), any(), any());
    }

    @Test
    void phoneRegex_rejectsHyphensOnlyAndAcceptsValidDigits() {
        AppointmentCreateRequestDTO hyphens = AppointmentCreateRequestDTO.builder()
                .fullName("Test").age(25).phone("----------").appointmentDate(LocalDate.of(2027, 2, 1))
                .slot("10:00 AM").consent(true).doctorId(5L).build();
        assertFalse(validator.validate(hyphens).isEmpty());

        AppointmentCreateRequestDTO valid = AppointmentCreateRequestDTO.builder()
                .fullName("Test").age(25).phone("+91 98765-43210").appointmentDate(LocalDate.of(2027, 2, 1))
                .slot("10:00 AM").consent(true).doctorId(5L).build();
        assertTrue(validator.validate(valid).isEmpty());
    }
}
