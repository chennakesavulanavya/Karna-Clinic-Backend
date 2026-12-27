package com.karnaclinic.security;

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

import java.net.ConnectException;
import java.net.SocketTimeoutException;
import java.time.Clock;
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
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.ReentrantLock;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.SimpleTransactionStatus;

import com.karnaclinic.controller.AppointmentController;
import com.karnaclinic.controller.PaymentController;
import com.karnaclinic.dto.AppointmentCreateRequestDTO;
import com.karnaclinic.dto.AppointmentSummaryDTO;
import com.karnaclinic.dto.PaymentOrderRequestDTO;
import com.karnaclinic.dto.PaymentOrderResponseDTO;
import com.karnaclinic.entity.Appointment;
import com.karnaclinic.entity.Doctor;
import com.karnaclinic.repository.AppointmentRepository;
import com.karnaclinic.repository.DoctorRepository;
import com.karnaclinic.service.AppointmentService;
import com.karnaclinic.service.EmailService;
import com.karnaclinic.service.MeetingAccessService;
import com.karnaclinic.service.MeetingService;
import com.karnaclinic.service.RazorpayService;
import com.karnaclinic.service.WhatsAppService;

import jakarta.validation.Validation;
import jakarta.validation.Validator;

/**
 * Phase 2.6A regression tests covering:
 * <ul>
 *   <li>P25-HIGH-01: Concurrent Razorpay order creation, idempotent retries, ambiguous
 *       timeouts, expired leases, and cross-appointment order-reuse prevention.</li>
 *   <li>P25-HIGH-02: Bean Validation, past-date/elapsed-slot rejection (IST), invalid
 *       slot allowlist, duplicate slot rejection, and concurrent slot-claim serialization.</li>
 * </ul>
 */
@ExtendWith(MockitoExtension.class)
class Phase26APaymentAppointmentSecurityTests {

    private static final String TEST_HMAC = "phase26a-test-hmac-secret-not-for-prod-123";
    // Fixed clock: 2026-12-24 10:15 AM IST (04:45 UTC)
    private static final Instant FIXED_INSTANT = Instant.parse("2026-12-24T04:45:00Z");
    private static final Clock FIXED_CLOCK = Clock.fixed(FIXED_INSTANT, ZoneOffset.UTC);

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
    private PlatformTransactionManager lockedTxManager;
    private AppointmentService appointmentService;
    private AppointmentController appointmentController;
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
        appointmentService = buildAppointmentService(FIXED_CLOCK);
        appointmentController = new AppointmentController(appointmentService, meetingAccessService);
        validator = Validation.buildDefaultValidatorFactory().getValidator();
    }

    private AppointmentService buildAppointmentService(Clock clock) {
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
                    clock);
        } catch (Exception ex) {
            throw new RuntimeException(ex);
        }
    }

    private RazorpayService buildRazorpayService(
            AppointmentService svc,
            OrderProvider provider) {
        try {
            var ctor = RazorpayService.class.getDeclaredConstructor(
                    AppointmentRepository.class,
                    AppointmentService.class,
                    PlatformTransactionManager.class,
                    Clock.class);
            ctor.setAccessible(true);
            RazorpayService service = new RazorpayService(appointmentRepository, svc, lockedTxManager) {
                @Override
                protected String createProviderOrder(int authoritativeAmountInr, String appointmentRef) throws Exception {
                    return provider.create(authoritativeAmountInr, appointmentRef);
                }
            };
            ReflectionTestUtils.setField(service, "clock", FIXED_CLOCK);
            ReflectionTestUtils.setField(service, "keyId", "rzp_test_key");
            ReflectionTestUtils.setField(service, "keySecret", "rzp_test_secret_unit");
            return service;
        } catch (Exception ex) {
            throw new RuntimeException(ex);
        }
    }

    @FunctionalInterface
    private interface OrderProvider {
        String create(int amountInr, String ref) throws Exception;
    }

    private Doctor activeDoctor(Long id, double fee) {
        return Doctor.builder()
                .id(id)
                .fullName("Dr. Secure")
                .specialization("General")
                .active(true)
                .available(true)
                .consultationFee(fee)
                .build();
    }

    private Appointment pendingPaymentAppt(String ref, Long doctorId) {
        return Appointment.builder()
                .id(10L)
                .appointmentId(ref)
                .doctorId(doctorId)
                .paymentStatus("PENDING_PAYMENT")
                .status("PENDING_PAYMENT")
                .paymentAmount(500)
                .razorpayOrderStatus("NONE")
                .build();
    }

    private AppointmentCreateRequestDTO validRequest(Long doctorId, LocalDate date, String slot) {
        return AppointmentCreateRequestDTO.builder()
                .fullName("Synthetic Patient")
                .age(31)
                .phone("9000000033")
                .email("patient@example.test")
                .issue("Routine checkup")
                .appointmentDate(date)
                .slot(slot)
                .consent(true)
                .doctorId(doctorId)
                .build();
    }

    // =========================================================================
    // P25-HIGH-01: Concurrent Razorpay Order Creation Tests
    // =========================================================================

    @Test
    void orderCreation_twoConcurrentRequestsCreateOnlyOneProviderOrder() throws Exception {
        Appointment appt = pendingPaymentAppt("KC-ORD1", 5L);
        Doctor doc = activeDoctor(5L, 500.0);
        when(appointmentRepository.findByAppointmentIdForUpdate("KC-ORD1")).thenReturn(Optional.of(appt));
        when(appointmentRepository.findByRazorpayOrderId("order_once")).thenReturn(Optional.empty());
        when(appointmentRepository.save(any(Appointment.class))).thenAnswer(inv -> inv.getArgument(0));
        when(doctorRepository.findById(5L)).thenReturn(Optional.of(doc));

        AtomicInteger providerCalls = new AtomicInteger(0);
        CountDownLatch insideProvider = new CountDownLatch(1);
        CountDownLatch releaseProvider = new CountDownLatch(1);

        RazorpayService rzp = buildRazorpayService(appointmentService, (amount, ref) -> {
            providerCalls.incrementAndGet();
            insideProvider.countDown();
            releaseProvider.await();
            return "order_once";
        });

        PaymentOrderRequestDTO req = new PaymentOrderRequestDTO();
        req.setAppointmentId("KC-ORD1");
        req.setAmount(500);

        ExecutorService pool = Executors.newFixedThreadPool(2);
        Future<PaymentOrderResponseDTO> f1 = pool.submit(() -> rzp.createOrder(req));
        insideProvider.await(); // Request 1 holds DB lease and is OUTSIDE DB lock calling Razorpay!

        // Request 2 arrives concurrently -> must fail with 409 Conflict immediately (no 2nd provider call!)
        IllegalStateException conflict = assertThrows(IllegalStateException.class, () -> rzp.createOrder(req));
        assertTrue(conflict.getMessage().toLowerCase().contains("already being created"));

        releaseProvider.countDown();
        PaymentOrderResponseDTO resp = f1.get();
        pool.shutdown();

        assertEquals("order_once", resp.getOrderId());
        assertEquals(1, providerCalls.get());
        assertEquals("CREATED", appt.getRazorpayOrderStatus());
        assertNull(appt.getRazorpayOrderLeaseUntil());
    }

    @Test
    void orderCreation_repeatedCallAfterSuccessReturnsExistingOrderIdempotently() {
        Appointment appt = pendingPaymentAppt("KC-ORD2", 5L);
        appt.setRazorpayOrderId("order_existing_2");
        appt.setRazorpayOrderStatus("CREATED");
        when(appointmentRepository.findByAppointmentIdForUpdate("KC-ORD2")).thenReturn(Optional.of(appt));
        when(doctorRepository.findById(5L)).thenReturn(Optional.of(activeDoctor(5L, 500.0)));

        AtomicInteger providerCalls = new AtomicInteger(0);
        RazorpayService rzp = buildRazorpayService(appointmentService, (amount, ref) -> {
            providerCalls.incrementAndGet();
            return "order_should_not_be_created";
        });

        PaymentOrderRequestDTO req = new PaymentOrderRequestDTO();
        req.setAppointmentId("KC-ORD2");
        PaymentOrderResponseDTO resp = rzp.createOrder(req);

        assertEquals("order_existing_2", resp.getOrderId());
        assertEquals(500, resp.getAmount());
        assertEquals(0, providerCalls.get());
    }

    @Test
    void orderCreation_ambiguousTimeoutFailsClosedAndBlocksBlindRetry() {
        Appointment appt = pendingPaymentAppt("KC-ORD3", 5L);
        when(appointmentRepository.findByAppointmentIdForUpdate("KC-ORD3")).thenReturn(Optional.of(appt));
        when(appointmentRepository.save(any(Appointment.class))).thenAnswer(inv -> inv.getArgument(0));
        when(doctorRepository.findById(5L)).thenReturn(Optional.of(activeDoctor(5L, 500.0)));

        AtomicInteger providerCalls = new AtomicInteger(0);
        RazorpayService rzp = buildRazorpayService(appointmentService, (amount, ref) -> {
            providerCalls.incrementAndGet();
            throw new SocketTimeoutException("Simulated mid-flight read timeout");
        });

        PaymentOrderRequestDTO req = new PaymentOrderRequestDTO();
        req.setAppointmentId("KC-ORD3");
        assertThrows(IllegalStateException.class, () -> rzp.createOrder(req));
        assertEquals("AMBIGUOUS", appt.getRazorpayOrderStatus());
        assertNull(appt.getRazorpayOrderLeaseUntil());

        // Subsequent blind retry must be rejected with conflict (HTTP 409) without calling provider!
        PaymentController controller = new PaymentController(rzp);
        ResponseEntity<?> retryResp = controller.createOrder(req);
        assertEquals(HttpStatus.CONFLICT, retryResp.getStatusCode());
        assertEquals(1, providerCalls.get());
    }

    @Test
    void orderCreation_definiteConnectFailureResetsStatusAllowingSafeRetry() {
        Appointment appt = pendingPaymentAppt("KC-ORD4", 5L);
        when(appointmentRepository.findByAppointmentIdForUpdate("KC-ORD4")).thenReturn(Optional.of(appt));
        when(appointmentRepository.findByRazorpayOrderId("order_after_retry")).thenReturn(Optional.empty());
        when(appointmentRepository.save(any(Appointment.class))).thenAnswer(inv -> inv.getArgument(0));
        when(doctorRepository.findById(5L)).thenReturn(Optional.of(activeDoctor(5L, 500.0)));

        AtomicBoolean first = new AtomicBoolean(true);
        RazorpayService rzp = buildRazorpayService(appointmentService, (amount, ref) -> {
            if (first.getAndSet(false)) {
                throw new ConnectException("DNS/connect refused before send");
            }
            return "order_after_retry";
        });

        PaymentOrderRequestDTO req = new PaymentOrderRequestDTO();
        req.setAppointmentId("KC-ORD4");
        assertThrows(RuntimeException.class, () -> rzp.createOrder(req));
        assertEquals("NONE", appt.getRazorpayOrderStatus());

        PaymentOrderResponseDTO ok = rzp.createOrder(req);
        assertEquals("order_after_retry", ok.getOrderId());
        assertEquals("CREATED", appt.getRazorpayOrderStatus());
    }

    @Test
    void orderCreation_rejectsOrderIdAlreadyBoundToAnotherAppointment() {
        Appointment appt = pendingPaymentAppt("KC-ORD5", 5L);
        Appointment victim = pendingPaymentAppt("KC-VICTIM", 5L);
        victim.setRazorpayOrderId("order_dup_99");

        when(appointmentRepository.findByAppointmentIdForUpdate("KC-ORD5")).thenReturn(Optional.of(appt));
        when(appointmentRepository.findByRazorpayOrderId("order_dup_99")).thenReturn(Optional.of(victim));
        when(appointmentRepository.save(any(Appointment.class))).thenAnswer(inv -> inv.getArgument(0));
        when(doctorRepository.findById(5L)).thenReturn(Optional.of(activeDoctor(5L, 500.0)));

        RazorpayService rzp = buildRazorpayService(appointmentService, (amount, ref) -> "order_dup_99");

        PaymentOrderRequestDTO req = new PaymentOrderRequestDTO();
        req.setAppointmentId("KC-ORD5");
        assertThrows(IllegalStateException.class, () -> rzp.createOrder(req));
        assertNull(appt.getRazorpayOrderId());
        assertEquals("AMBIGUOUS", appt.getRazorpayOrderStatus());
    }

    // =========================================================================
    // P25-HIGH-02: Appointment Validation, Past Date, Slot Allowlist & Races
    // =========================================================================

    @Test
    void booking_rejectsPastDateElapsedTodaySlotAndInvalidSlot() {
        LocalDate todayIst = LocalDate.now(FIXED_CLOCK.withZone(ZoneId.of("Asia/Kolkata"))); // 2026-12-24 10:15 IST
        LocalDate yesterday = todayIst.minusDays(1);

        // Past date
        assertEquals(HttpStatus.BAD_REQUEST,
                appointmentController.createAppointment(validRequest(5L, yesterday, "11:00 AM")).getStatusCode());
        // Elapsed slot today (10:00 AM <= 10:15 AM IST)
        assertEquals(HttpStatus.BAD_REQUEST,
                appointmentController.createAppointment(validRequest(5L, todayIst, "10:00 AM")).getStatusCode());
        // Invalid slot label
        assertEquals(HttpStatus.BAD_REQUEST,
                appointmentController.createAppointment(validRequest(5L, todayIst.plusDays(1), "3:17 AM")).getStatusCode());

        verify(appointmentRepository, never()).save(any());
        verify(meetingService, never()).enqueueMeetingCreation(any());
    }

    @Test
    void booking_rejectsDuplicateSlotAndHandlesConcurrentSlotRace() throws Exception {
        LocalDate date = LocalDate.of(2027, 1, 10);
        Doctor doc = activeDoctor(5L, 500.0);
        when(doctorRepository.findById(5L)).thenReturn(Optional.of(doc));
        when(doctorRepository.findByIdForUpdate(5L)).thenReturn(Optional.of(doc));

        AtomicBoolean slotTaken = new AtomicBoolean(false);
        when(appointmentRepository.existsActiveBookingForSlot(
                eq(5L), eq(date), eq("10:30 AM"), eq(AppointmentService.SLOT_BLOCKING_STATUSES)))
                .thenAnswer(inv -> slotTaken.get());
        when(appointmentRepository.save(any(Appointment.class))).thenAnswer(inv -> {
            Appointment a = inv.getArgument(0);
            a.setId(501L);
            slotTaken.set(true);
            return a;
        });

        ExecutorService pool = Executors.newFixedThreadPool(2);
        CountDownLatch start = new CountDownLatch(1);
        Future<ResponseEntity<?>> f1 = pool.submit(() -> {
            start.await();
            return appointmentController.createAppointment(validRequest(5L, date, "10:30 AM"));
        });
        Future<ResponseEntity<?>> f2 = pool.submit(() -> {
            start.await();
            return appointmentController.createAppointment(validRequest(5L, date, "10:30 AM"));
        });
        start.countDown();
        ResponseEntity<?> r1 = f1.get();
        ResponseEntity<?> r2 = f2.get();
        pool.shutdown();

        long okCount = List.of(r1, r2).stream().filter(r -> r.getStatusCode() == HttpStatus.OK).count();
        long conflictCount = List.of(r1, r2).stream().filter(r -> r.getStatusCode() == HttpStatus.CONFLICT).count();
        assertEquals(1, okCount);
        assertEquals(1, conflictCount);
        verify(appointmentRepository, times(1)).save(any());
    }

    @Test
    void booking_validFutureSameDaySlotAndFreeBookingSucceed() {
        LocalDate todayIst = LocalDate.now(FIXED_CLOCK.withZone(ZoneId.of("Asia/Kolkata")));
        Doctor freeDoc = activeDoctor(6L, 0.0);
        when(doctorRepository.findById(6L)).thenReturn(Optional.of(freeDoc));
        when(doctorRepository.findByIdForUpdate(6L)).thenReturn(Optional.of(freeDoc));
        when(appointmentRepository.existsActiveBookingForSlot(
                eq(6L), eq(todayIst), eq("11:00 AM"), eq(AppointmentService.SLOT_BLOCKING_STATUSES)))
                .thenReturn(false);
        when(appointmentRepository.save(any(Appointment.class))).thenAnswer(inv -> {
            Appointment a = inv.getArgument(0);
            if (a.getId() == null) {
                a.setId(601L);
            }
            return a;
        });
        when(meetingService.provisionMeetingForAppointment(601L)).thenAnswer(inv -> Appointment.builder()
                .id(601L)
                .appointmentId("KC-FREE601")
                .paymentStatus("NOT_REQUIRED")
                .status("BOOKED")
                .meetingStatus("READY")
                .meetingLink("https://meet.google.com/safe-free-ok")
                .confirmationSent(true)
                .build());

        ResponseEntity<?> resp = appointmentController.createAppointment(validRequest(6L, todayIst, "11:00 AM"));
        assertEquals(HttpStatus.OK, resp.getStatusCode());
        AppointmentSummaryDTO dto = (AppointmentSummaryDTO) resp.getBody();
        assertNotNull(dto);
        assertEquals("NOT_REQUIRED", dto.getPaymentStatus());
        assertTrue(dto.isCanJoinMeeting());
    }

    @Test
    void availableSlots_excludesPastDatesAndElapsedTodaySlotsAndBlockingStatuses() {
        LocalDate todayIst = LocalDate.now(FIXED_CLOCK.withZone(ZoneId.of("Asia/Kolkata"))); // 10:15 IST
        when(doctorRepository.findById(5L)).thenReturn(Optional.of(activeDoctor(5L, 500.0)));
        assertTrue(appointmentService.getAvailableSlots(5L, todayIst.minusDays(1)).isEmpty());

        when(appointmentRepository.findByDoctorIdAndAppointmentDateAndStatusIn(
                eq(5L), eq(todayIst), eq(AppointmentService.SLOT_BLOCKING_STATUSES)))
                .thenReturn(List.of(
                        Appointment.builder().slot("11:00 AM").status("IN_PROGRESS").build(),
                        Appointment.builder().slot("12:00 PM").status("COMPLETED").build()));

        List<String> open = appointmentService.getAvailableSlots(5L, todayIst);
        assertFalse(open.contains("9:00 AM"));  // elapsed
        assertFalse(open.contains("10:00 AM")); // elapsed
        assertFalse(open.contains("11:00 AM")); // IN_PROGRESS
        assertFalse(open.contains("12:00 PM")); // COMPLETED
        assertTrue(open.contains("10:30 AM"));  // still in future
        assertTrue(open.contains("11:30 AM"));
    }

    @Test
    void beanValidation_rejectsMalformedAppointmentAndOrderRequests() {
        AppointmentCreateRequestDTO invalid = AppointmentCreateRequestDTO.builder()
                .fullName("")
                .age(200)
                .phone("abc")
                .email("not-an-email")
                .appointmentDate(null)
                .slot("")
                .consent(false)
                .doctorId(-1L)
                .build();
        assertFalse(validator.validate(invalid).isEmpty());
        assertTrue(validator.validate(validRequest(5L, LocalDate.of(2027, 2, 1), "10:00 AM")).isEmpty());

        PaymentOrderRequestDTO blankOrder = new PaymentOrderRequestDTO();
        blankOrder.setAppointmentId(" ");
        assertFalse(validator.validate(blankOrder).isEmpty());
    }
}
