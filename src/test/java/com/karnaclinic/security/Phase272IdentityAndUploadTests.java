package com.karnaclinic.security;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.SimpleTransactionStatus;
import org.springframework.web.multipart.MaxUploadSizeExceededException;
import org.springframework.web.multipart.MultipartFile;

import com.karnaclinic.config.ValidationExceptionHandler;
import com.karnaclinic.controller.MedicalReportController;
import com.karnaclinic.controller.PatientReportVerificationController;
import com.karnaclinic.controller.PaymentController;
import com.karnaclinic.dto.PaymentVerifyDTO;
import com.karnaclinic.entity.Appointment;
import com.karnaclinic.entity.PatientReportOtpChallenge;
import com.karnaclinic.repository.AppointmentReportRepository;
import com.karnaclinic.repository.AppointmentRepository;
import com.karnaclinic.repository.PatientReportOtpChallengeRepository;
import com.karnaclinic.service.EmailService;
import com.karnaclinic.service.FileValidationService;
import com.karnaclinic.service.MedicalReportService;
import com.karnaclinic.service.MeetingAccessService;
import com.karnaclinic.service.PatientReportOtpService;
import com.karnaclinic.service.RazorpayService;
import com.karnaclinic.service.ReportAccessService;
import com.karnaclinic.service.SupabaseStorageService;

/**
 * Phase 2.7.2 security regression tests covering:
 * <ul>
 *   <li>Finding 1: Independent email OTP verification before issuing {@code X-Report-Token}
 *       (payment alone rejected, valid OTP, wrong/expired/replayed OTP, attempt limits,
 *       resend cooldown/hourly quota, contact-identity change invalidation, third-party payer,
 *       zero-fee bookings, non-enumerating responses).</li>
 *   <li>Finding 2: Strict single-file backend upload enforcement, exact 10 MB boundary,
 *       direct multi-file API rejection, and oversized 413 mapping.</li>
 * </ul>
 */
@ExtendWith(MockitoExtension.class)
class Phase272IdentityAndUploadTests {

    private static final String REPORT_SECRET = "report-secret-phase-272-32-bytes-minimum!";
    private static final String MEET_SECRET = "meet-secret-phase-272-32-bytes-minimum-2!";
    private static final Instant T0 = Instant.parse("2026-12-24T12:00:00Z");

    @Mock
    private AppointmentRepository appointmentRepository;
    @Mock
    private PatientReportOtpChallengeRepository otpRepository;
    @Mock
    private AppointmentReportRepository reportRepository;
    @Mock
    private EmailService emailService;
    @Mock
    private SupabaseStorageService storageService;
    @Mock
    private RazorpayService razorpayService;

    private PlatformTransactionManager mockTx() {
        PlatformTransactionManager tx = mock(PlatformTransactionManager.class);
        lenient().when(tx.getTransaction(any())).thenReturn(new SimpleTransactionStatus());
        return tx;
    }

    private Appointment paidAppt() {
        return Appointment.builder()
                .id(100L)
                .appointmentId("KC-OTP100")
                .doctorId(5L)
                .fullName("Alice Test")
                .email("alice@example.test")
                .phone("9876543210")
                .paymentStatus("SUCCESS")
                .status("BOOKED")
                .build();
    }

    private byte[] pdfBytesOfSize(int size) {
        byte[] data = new byte[size];
        byte[] header = "%PDF-1.4\n".getBytes(StandardCharsets.UTF_8);
        System.arraycopy(header, 0, data, 0, header.length);
        return data;
    }

    private PatientReportVerificationController otpController(Clock clock, ReportAccessService rptSvc) {
        PatientReportOtpService svc = new PatientReportOtpService(
                appointmentRepository, otpRepository, emailService,
                rptSvc, mockTx(), REPORT_SECRET, clock);
        return new PatientReportVerificationController(svc);
    }

    // =========================================================================
    // Finding 1: Independent Email OTP Verification
    // =========================================================================

    @Test
    void thirdPartyPayerDoesNotReceiveReportTokenOnPaymentVerify() {
        Appointment paid = paidAppt();
        when(razorpayService.verifyAndFinalizePayment(any(PaymentVerifyDTO.class))).thenReturn(paid);
        PaymentController paymentCtrl = new PaymentController(razorpayService, new ReportAccessService(REPORT_SECRET));

        ResponseEntity<?> resp = paymentCtrl.verifyPayment(new PaymentVerifyDTO());
        assertEquals(HttpStatus.OK, resp.getStatusCode());
        assertEquals("PAYMENT_VERIFIED", resp.getBody());
        assertNull(resp.getHeaders().getFirst("X-Report-Token"));
    }

    @Test
    void validOtpIssuesReportToken_andReplayedExpiredOrWrongOtpFail() {
        Clock clock = Clock.fixed(T0, ZoneOffset.UTC);
        ReportAccessService rptSvc = new ReportAccessService(REPORT_SECRET, "", clock);
        PatientReportVerificationController ctrl = otpController(clock, rptSvc);

        Appointment paid = paidAppt();
        when(appointmentRepository.findByIdForUpdate(100L)).thenReturn(Optional.of(paid));
        when(otpRepository.findTopByAppointmentIdOrderByCreatedAtDesc(100L))
                .thenReturn(Optional.empty());
        when(otpRepository.countByAppointmentIdAndCreatedAtAfter(eq(100L), any())).thenReturn(0L);
        when(otpRepository.findByAppointmentIdAndConsumedAtIsNull(100L)).thenReturn(List.of());

        AtomicReference<PatientReportOtpChallenge> savedChallenge = new AtomicReference<>();
        when(otpRepository.save(any())).thenAnswer(inv -> {
            PatientReportOtpChallenge c = inv.getArgument(0);
            savedChallenge.set(c);
            return c;
        });

        ArgumentCaptor<String> otpCap = ArgumentCaptor.forClass(String.class);
        when(emailService.sendPatientReportOtpEmail(eq("alice@example.test"), anyString(), eq("KC-OTP100"), otpCap.capture()))
                .thenReturn(true);

        // Request OTP — response MUST NOT contain OTP value!
        ResponseEntity<?> reqResp = ctrl.requestOtp(100L, Map.of("appointmentId", "KC-OTP100", "email", "alice@example.test"));
        assertEquals(HttpStatus.OK, reqResp.getStatusCode());
        String sentOtp = otpCap.getValue();
        assertTrue(sentOtp.matches("^[0-9]{6}$"));
        assertFalse(reqResp.getBody().toString().contains(sentOtp));
        assertNotNull(savedChallenge.get());
        assertFalse(savedChallenge.get().getOtpHash().equals(sentOtp)); // hashed, never plaintext!

        // Wrong OTP -> 403 and attemptCount incremented
        when(otpRepository.findTopByAppointmentIdAndConsumedAtIsNullOrderByCreatedAtDesc(100L))
                .thenReturn(Optional.of(savedChallenge.get()));
        String wrongOtp = sentOtp.equals("123456") ? "654321" : "123456";
        assertEquals(HttpStatus.FORBIDDEN,
                ctrl.verifyOtp(100L, Map.of("appointmentId", "KC-OTP100", "email", "alice@example.test", "otp", wrongOtp)).getStatusCode());
        assertEquals(1, savedChallenge.get().getAttemptCount());

        // Valid OTP -> 200 with X-Report-Token header and consumedAt set
        ResponseEntity<?> okResp = ctrl.verifyOtp(100L, Map.of("appointmentId", "KC-OTP100", "email", "alice@example.test", "otp", sentOtp));
        assertEquals(HttpStatus.OK, okResp.getStatusCode());
        String token = okResp.getHeaders().getFirst("X-Report-Token");
        assertNotNull(token);
        assertTrue(rptSvc.verifyPatientReportToken(token, paid));
        assertNotNull(savedChallenge.get().getConsumedAt());

        // Replay same OTP -> 403
        when(otpRepository.findTopByAppointmentIdAndConsumedAtIsNullOrderByCreatedAtDesc(100L))
                .thenReturn(Optional.empty());
        assertEquals(HttpStatus.FORBIDDEN,
                ctrl.verifyOtp(100L, Map.of("appointmentId", "KC-OTP100", "email", "alice@example.test", "otp", sentOtp)).getStatusCode());

        // Expired OTP -> 403
        savedChallenge.get().setConsumedAt(null);
        savedChallenge.get().setExpiresAt(LocalDateTime.ofInstant(T0.minusSeconds(1), ZoneOffset.UTC));
        when(otpRepository.findTopByAppointmentIdAndConsumedAtIsNullOrderByCreatedAtDesc(100L))
                .thenReturn(Optional.of(savedChallenge.get()));
        assertEquals(HttpStatus.FORBIDDEN,
                ctrl.verifyOtp(100L, Map.of("appointmentId", "KC-OTP100", "email", "alice@example.test", "otp", sentOtp)).getStatusCode());
    }

    @Test
    void otpEnforcesRateLimitsMaxAttemptsContactChangeZeroFeeAndUnpaidBlock() {
        Clock clock = Clock.fixed(T0, ZoneOffset.UTC);
        ReportAccessService rptSvc = new ReportAccessService(REPORT_SECRET, "", clock);
        PatientReportVerificationController ctrl = otpController(clock, rptSvc);

        // 1) Unpaid booking -> 409 Conflict
        Appointment unpaid = paidAppt();
        unpaid.setPaymentStatus("PENDING_PAYMENT");
        when(appointmentRepository.findByIdForUpdate(100L)).thenReturn(Optional.of(unpaid));
        assertEquals(HttpStatus.CONFLICT,
                ctrl.requestOtp(100L, Map.of("appointmentId", "KC-OTP100", "email", "alice@example.test")).getStatusCode());
        verify(emailService, never()).sendPatientReportOtpEmail(anyString(), anyString(), anyString(), anyString());

        // 2) Zero-fee booking (NOT_REQUIRED) IS eligible for independent email OTP!
        Appointment freeAppt = paidAppt();
        freeAppt.setPaymentStatus("NOT_REQUIRED");
        when(appointmentRepository.findByIdForUpdate(100L)).thenReturn(Optional.of(freeAppt));
        when(otpRepository.findTopByAppointmentIdOrderByCreatedAtDesc(100L)).thenReturn(Optional.empty());
        when(otpRepository.countByAppointmentIdAndCreatedAtAfter(eq(100L), any())).thenReturn(0L);
        when(otpRepository.findByAppointmentIdAndConsumedAtIsNull(100L)).thenReturn(List.of());
        when(emailService.sendPatientReportOtpEmail(eq("alice@example.test"), anyString(), eq("KC-OTP100"), anyString()))
                .thenReturn(true);
        assertEquals(HttpStatus.OK,
                ctrl.requestOtp(100L, Map.of("appointmentId", "KC-OTP100", "email", "alice@example.test")).getStatusCode());

        // 3) Third-party wrong email -> generic 200 without sending email!
        org.mockito.Mockito.clearInvocations(emailService);
        ResponseEntity<?> wrongEmailResp = ctrl.requestOtp(100L, Map.of("appointmentId", "KC-OTP100", "email", "attacker@example.test"));
        assertEquals(HttpStatus.OK, wrongEmailResp.getStatusCode());
        verify(emailService, never()).sendPatientReportOtpEmail(anyString(), anyString(), anyString(), anyString());

        // 4) Resend cooldown (< 60s) -> 429
        PatientReportOtpChallenge recent = PatientReportOtpChallenge.builder()
                .appointmentId(100L)
                .contactFingerprint("fp")
                .otpHash("h")
                .attemptCount(0)
                .maxAttempts(5)
                .expiresAt(LocalDateTime.ofInstant(T0.plusSeconds(590), ZoneOffset.UTC))
                .lastSentAt(LocalDateTime.ofInstant(T0.minusSeconds(10), ZoneOffset.UTC))
                .createdAt(LocalDateTime.ofInstant(T0.minusSeconds(10), ZoneOffset.UTC))
                .build();
        when(otpRepository.findTopByAppointmentIdOrderByCreatedAtDesc(100L))
                .thenReturn(Optional.of(recent));
        assertEquals(HttpStatus.TOO_MANY_REQUESTS,
                ctrl.requestOtp(100L, Map.of("appointmentId", "KC-OTP100", "email", "alice@example.test")).getStatusCode());

        // 5) Hourly cap (5 sent) -> 429
        recent.setLastSentAt(LocalDateTime.ofInstant(T0.minusSeconds(120), ZoneOffset.UTC));
        when(otpRepository.countByAppointmentIdAndCreatedAtAfter(eq(100L), any())).thenReturn(5L);
        assertEquals(HttpStatus.TOO_MANY_REQUESTS,
                ctrl.requestOtp(100L, Map.of("appointmentId", "KC-OTP100", "email", "alice@example.test")).getStatusCode());

        // 6) Contact changed after challenge issued -> 403
        Appointment changedContact = paidAppt();
        changedContact.setEmail("changed@example.test");
        when(appointmentRepository.findByIdForUpdate(100L)).thenReturn(Optional.of(changedContact));
        recent.setContactFingerprint("old-contact-fp");
        when(otpRepository.findTopByAppointmentIdAndConsumedAtIsNullOrderByCreatedAtDesc(100L))
                .thenReturn(Optional.of(recent));
        assertEquals(HttpStatus.FORBIDDEN,
                ctrl.verifyOtp(100L, Map.of("appointmentId", "KC-OTP100", "email", "changed@example.test", "otp", "123456")).getStatusCode());

        // 7) Exhausted attempts (5/5) -> 403
        recent.setAttemptCount(5);
        assertEquals(HttpStatus.FORBIDDEN,
                ctrl.verifyOtp(100L, Map.of("appointmentId", "KC-OTP100", "email", "changed@example.test", "otp", "123456")).getStatusCode());
    }

    // =========================================================================
    // Finding 2: Strict Single-File Backend Upload & Exact 10 MB Boundary
    // =========================================================================

    @Test
    void backendStrictlyRejectsMultiFileRequestsAndAcceptsExact10MbSingleFile() {
        Appointment paid = paidAppt();
        ReportAccessService rptSvc = new ReportAccessService(REPORT_SECRET);
        MeetingAccessService meetSvc = new MeetingAccessService(MEET_SECRET);
        MedicalReportService reportService = new MedicalReportService(
                appointmentRepository, reportRepository, new FileValidationService(),
                storageService, meetSvc, rptSvc, mockTx());
        MedicalReportController ctrl = new MedicalReportController(reportService);

        String validToken = rptSvc.generatePatientReportToken(paid);
        when(appointmentRepository.findById(100L)).thenReturn(Optional.of(paid));
        when(appointmentRepository.findByIdForUpdate(100L)).thenReturn(Optional.of(paid));
        when(storageService.isConfigured()).thenReturn(true);
        when(storageService.getMedicalReportsBucket()).thenReturn("medical-reports");
        when(reportRepository.countByAppointmentIdAndStatus(100L, "ACTIVE")).thenReturn(0L);
        when(reportRepository.save(any())).thenAnswer(inv -> inv.getArgument(0));
        when(storageService.createSignedUrl(eq("medical-reports"), anyString(), eq(300)))
                .thenReturn("https://clinic.supabase.co/storage/v1/object/sign/ok");

        // Direct API call sending 2 files in one multipart request -> REJECTED 400!
        MockMultipartFile small1 = new MockMultipartFile("files", "a.pdf", "application/pdf", pdfBytesOfSize(32));
        MockMultipartFile small2 = new MockMultipartFile("files", "b.pdf", "application/pdf", pdfBytesOfSize(32));
        assertEquals(HttpStatus.BAD_REQUEST,
                ctrl.uploadReports(100L, new MultipartFile[]{small1, small2}, validToken).getStatusCode());
        verify(storageService, never()).uploadPrivateObject(anyString(), anyString(), any(), anyString());

        // Single file at EXACT 10 MB boundary -> ACCEPTED 200!
        MockMultipartFile exact10Mb = new MockMultipartFile(
                "files", "exact10mb.pdf", "application/pdf", pdfBytesOfSize(10 * 1024 * 1024));
        assertEquals(HttpStatus.OK,
                ctrl.uploadReports(100L, new MultipartFile[]{exact10Mb}, validToken).getStatusCode());

        // 1 byte over 10 MB -> REJECTED 400 by validator (and 413 by multipart handler!)
        MockMultipartFile over10Mb = new MockMultipartFile(
                "files", "over10mb.pdf", "application/pdf", pdfBytesOfSize(10 * 1024 * 1024 + 1));
        assertEquals(HttpStatus.BAD_REQUEST,
                ctrl.uploadReports(100L, new MultipartFile[]{over10Mb}, validToken).getStatusCode());

        ValidationExceptionHandler exHandler = new ValidationExceptionHandler();
        assertEquals(HttpStatus.PAYLOAD_TOO_LARGE,
                exHandler.handleMaxUploadSize(new MaxUploadSizeExceededException(10L * 1024 * 1024)).getStatusCode());
    }
}
