package com.karnaclinic.security;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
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
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.beans.factory.BeanCreationException;
import org.springframework.boot.LazyInitializationBeanFactoryPostProcessor;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.core.env.MapPropertySource;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.SimpleTransactionStatus;
import org.springframework.web.client.RestTemplate;
import org.springframework.web.multipart.MaxUploadSizeExceededException;
import org.springframework.web.multipart.MultipartFile;

import com.karnaclinic.config.TokenSecretsValidator;
import com.karnaclinic.config.ValidationExceptionHandler;
import com.karnaclinic.controller.AppointmentController;
import com.karnaclinic.controller.MedicalReportController;
import com.karnaclinic.controller.MeetingController;
import com.karnaclinic.controller.PaymentController;
import com.karnaclinic.dto.MedicalReportListResponseDTO;
import com.karnaclinic.dto.MedicalReportResponseDTO;
import com.karnaclinic.dto.PaymentVerifyDTO;
import com.karnaclinic.entity.Appointment;
import com.karnaclinic.entity.AppointmentReport;
import com.karnaclinic.repository.AppointmentReportRepository;
import com.karnaclinic.repository.AppointmentRepository;
import com.karnaclinic.service.AppointmentService;
import com.karnaclinic.service.FileValidationService;
import com.karnaclinic.service.MedicalReportService;
import com.karnaclinic.service.MeetingAccessService;
import com.karnaclinic.service.MeetingService;
import com.karnaclinic.service.RazorpayService;
import com.karnaclinic.service.ReportAccessService;
import com.karnaclinic.service.SupabaseStorageService;

/**
 * Phase 2.7.1 regression tests closing all findings from
 * {@code KARNA_CLINIC_PHASE_2_7_INDEPENDENT_SECURITY_REVIEW.md}:
 * <ul>
 *   <li>P27R-HIGH-01: Dedicated {@code REPORT_TOKEN_SECRET}, strict purpose/role/identity binding,
 *       bidirectional meeting-vs-report isolation, {@code X-Report-Token} on verified payment only.</li>
 *   <li>P27R-MED-01: {@code MaxUploadSizeExceededException} mapped to HTTP 413.</li>
 *   <li>P27R-MED-02: Post-commit signing outage returns HTTP 200 with {@code signedUrl: null} without deleting blob.</li>
 *   <li>P27R-LOW-01/02/04: Origin-checked signed URLs, {@code CANCELLED} upload 409, FK delete 409.</li>
 * </ul>
 */
@ExtendWith(MockitoExtension.class)
class Phase271CorrectionTests {

    private static final String AUTH_KEY = "auth-key-phase-271-32-bytes-minimum-01";
    private static final String OAUTH_KEY = "oauth-key-phase-271-32-bytes-minimum-2";
    private static final String MEET_KEY = "meet-key-phase-271-32-bytes-minimum-03";
    private static final String RX_KEY = "rx-key-phase-271-32-bytes-minimum-0004";
    private static final String REPORT_KEY = "report-key-phase-271-32-bytes-min-0005";
    private static final String REPORT_PREV = "report-prev-phase-271-32-bytes-min-006";
    private static final String WA_APP_SECRET = "wa-app-secret-distinct-phase-271-12345";
    private static final String WA_VERIFY_TOKEN = "wa-verify-token-distinct-phase-271";
    private static final String RZP_SECRET = "rzp-webhook-secret-distinct-271-123456";
    private static final String AES_KEY_B64 = Base64.getEncoder().encodeToString(new byte[32]);
    private static final String SUPABASE_URL = "https://clinic.supabase.co";
    private static final String SERVICE_KEY = "synthetic-service-key-never-real-271";

    @Mock
    private AppointmentRepository appointmentRepository;
    @Mock
    private AppointmentReportRepository reportRepository;
    @Mock
    private SupabaseStorageService storageService;
    @Mock
    private AppointmentService appointmentService;
    @Mock
    private RazorpayService razorpayService;
    @Mock
    private MeetingService meetingService;

    private final FileValidationService validationService = new FileValidationService();
    private final MeetingAccessService meetingAccessService = new MeetingAccessService(MEET_KEY);
    private final ReportAccessService reportAccessService = new ReportAccessService(REPORT_KEY, REPORT_PREV, Clock.systemUTC());

    @AfterEach
    void tearDown() {
        SecurityContextHolder.clearContext();
    }

    private PlatformTransactionManager mockTx() {
        PlatformTransactionManager tx = mock(PlatformTransactionManager.class);
        lenient().when(tx.getTransaction(any())).thenReturn(new SimpleTransactionStatus());
        return tx;
    }

    private Appointment appt(Long id, String ref, String email, String phone, String status) {
        return Appointment.builder()
                .id(id)
                .appointmentId(ref)
                .doctorId(5L)
                .email(email)
                .phone(phone)
                .status(status)
                .medicalReports("")
                .build();
    }

    private byte[] pdfBytes() {
        return "%PDF-1.4\n1 0 obj\n<<>>\nendobj\n".getBytes(StandardCharsets.UTF_8);
    }

    private String signRaw(String key, String rawPayload) throws Exception {
        String encoded = Base64.getUrlEncoder().withoutPadding()
                .encodeToString(rawPayload.getBytes(StandardCharsets.UTF_8));
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(key.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        String sig = Base64.getUrlEncoder().withoutPadding()
                .encodeToString(mac.doFinal(encoded.getBytes(StandardCharsets.UTF_8)));
        return encoded + "." + sig;
    }

    private String patientFp(String key, Appointment a) throws Exception {
        String canonical = "patient-fp|" + a.getAppointmentId() + "|"
                + a.getEmail().toLowerCase() + "|" + a.getPhone();
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(key.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        return Base64.getUrlEncoder().withoutPadding()
                .encodeToString(mac.doFinal(canonical.getBytes(StandardCharsets.UTF_8)))
                .substring(0, 24);
    }

    private MedicalReportController buildReportController() {
        MedicalReportService svc = new MedicalReportService(
                appointmentRepository, reportRepository, validationService,
                storageService, meetingAccessService, reportAccessService, mockTx());
        return new MedicalReportController(svc);
    }

    // =========================================================================
    // P27R-HIGH-01: Token Isolation, Claims, Expiry, Rotation & Delivery
    // =========================================================================

    @Test
    void meetingAndReportTokensAreStrictlyMutuallyRejected() {
        Appointment a = appt(1L, "KC-ISO1", "p@example.test", "9876543210", "BOOKED");
        when(appointmentRepository.findById(1L)).thenReturn(Optional.of(a));
        when(appointmentService.getAppointmentById(1L)).thenReturn(a);

        String meetToken = meetingAccessService.generateToken("KC-ISO1", "PATIENT");
        String reportToken = reportAccessService.generatePatientReportToken(a);
        assertNotNull(meetToken);
        assertNotNull(reportToken);

        // Meeting token MUST NOT authorize report endpoints!
        MedicalReportController reportCtrl = buildReportController();
        MockMultipartFile pdf = new MockMultipartFile("files", "lab.pdf", "application/pdf", pdfBytes());
        assertEquals(HttpStatus.FORBIDDEN, reportCtrl.listReports(1L, meetToken).getStatusCode());
        assertEquals(HttpStatus.FORBIDDEN, reportCtrl.uploadReports(1L, new MultipartFile[]{pdf}, meetToken).getStatusCode());

        // Report token MUST NOT authorize meeting endpoints!
        MeetingController meetingCtrl = new MeetingController(appointmentService, meetingAccessService, meetingService);
        assertEquals(HttpStatus.FORBIDDEN, meetingCtrl.getAuthorizedMeetingLink(1L, reportToken).getStatusCode());
    }

    @Test
    void reportToken_enforcesAppointmentIdentityRolePurposeExpiryRotationAndStrictParsing() throws Exception {
        Instant now = Instant.parse("2026-12-24T10:00:00Z");
        Clock fixedNow = Clock.fixed(now, ZoneOffset.UTC);
        Clock expiredClock = Clock.fixed(now.plusSeconds(86_401), ZoneOffset.UTC);

        ReportAccessService current = new ReportAccessService(REPORT_KEY, REPORT_PREV, fixedNow);
        ReportAccessService prevOnly = new ReportAccessService(REPORT_PREV, "", fixedNow);
        ReportAccessService afterExpiry = new ReportAccessService(REPORT_KEY, REPORT_PREV, expiredClock);

        Appointment a = appt(2L, "KC-RPT2", "alice@example.test", "9111111111", "BOOKED");
        Appointment wrongAppt = appt(3L, "KC-RPT3", "alice@example.test", "9111111111", "BOOKED");
        Appointment wrongEmail = appt(2L, "KC-RPT2", "bob@example.test", "9111111111", "BOOKED");
        Appointment wrongPhone = appt(2L, "KC-RPT2", "alice@example.test", "9222222222", "BOOKED");

        String valid = current.generatePatientReportToken(a);
        assertTrue(current.verifyPatientReportToken(valid, a));
        assertFalse(current.verifyPatientReportToken(valid, wrongAppt));
        assertFalse(current.verifyPatientReportToken(valid, wrongEmail));
        assertFalse(current.verifyPatientReportToken(valid, wrongPhone));
        assertFalse(current.verifyPatientReportToken(valid + ".", a)); // trailing dot
        assertFalse(afterExpiry.verifyPatientReportToken(valid, a)); // expired after 24h

        // Previous key rotation works (verify-only)
        String prevToken = prevOnly.generatePatientReportToken(a);
        assertTrue(current.verifyPatientReportToken(prevToken, a));

        // Wrong purpose, wrong role, trailing pipe, extra component
        long future = now.getEpochSecond() + 3600;
        String fp = patientFp(REPORT_KEY, a);
        assertFalse(current.verifyPatientReportToken(signRaw(REPORT_KEY, "MEET|KC-RPT2|" + fp + "|PATIENT|" + future), a));
        assertFalse(current.verifyPatientReportToken(signRaw(REPORT_KEY, "RPT|KC-RPT2|" + fp + "|DOCTOR|" + future), a));
        assertFalse(current.verifyPatientReportToken(signRaw(REPORT_KEY, "RPT|KC-RPT2|" + fp + "|PATIENT|" + future + "|"), a));
        assertFalse(current.verifyPatientReportToken(signRaw(REPORT_KEY, "RPT|KC-RPT2|" + fp + "|PATIENT|" + future + "|extra"), a));

        // Missing/short secret fails closed
        ReportAccessService shortSvc = new ReportAccessService("too-short");
        assertNull(shortSvc.generatePatientReportToken(a));
        assertFalse(shortSvc.verifyPatientReportToken(valid, a));
    }

    @Test
    void paymentVerifyNeverIssuesReportTokenDirectly_requiresIndependentOtp() {
        Appointment paid = appt(10L, "KC-PAY10", "p@example.test", "9876543210", "BOOKED");
        when(razorpayService.verifyAndFinalizePayment(any(PaymentVerifyDTO.class))).thenReturn(paid);

        PaymentController ctrl = new PaymentController(razorpayService, reportAccessService);
        ResponseEntity<?> ok = ctrl.verifyPayment(new PaymentVerifyDTO());
        assertEquals(HttpStatus.OK, ok.getStatusCode());
        assertEquals("PAYMENT_VERIFIED", ok.getBody());
        assertEquals("no-store", ok.getHeaders().getCacheControl());
        assertEquals("no-referrer", ok.getHeaders().getFirst("Referrer-Policy"));
        // Phase 2.7.2: Paying does NOT prove caller is the patient -> NO X-Report-Token!
        assertNull(ok.getHeaders().getFirst("X-Report-Token"));

        // Failed payment verification returns 400 with NO report token
        when(razorpayService.verifyAndFinalizePayment(any(PaymentVerifyDTO.class)))
                .thenThrow(new IllegalArgumentException("PAYMENT_VERIFICATION_FAILED"));
        ResponseEntity<?> fail = ctrl.verifyPayment(new PaymentVerifyDTO());
        assertEquals(HttpStatus.BAD_REQUEST, fail.getStatusCode());
        assertNull(fail.getHeaders().getFirst("X-Report-Token"));
    }

    @Test
    void startupValidator_requiresDistinctStrongReportTokenSecretUnderLazyProd() {
        Map<String, Object> valid = new LinkedHashMap<>();
        valid.put("spring.main.lazy-initialization", "true");
        valid.put("token.secrets.strict-validation", "true");
        valid.put("AUTH_TOKEN_SECRET", AUTH_KEY);
        valid.put("GOOGLE_OAUTH_STATE_SECRET", OAUTH_KEY);
        valid.put("MEETING_TOKEN_SECRET", MEET_KEY);
        valid.put("PRESCRIPTION_TOKEN_SECRET", RX_KEY);
        valid.put("REPORT_TOKEN_SECRET", REPORT_KEY);
        valid.put("WHATSAPP_APP_SECRET", WA_APP_SECRET);
        valid.put("whatsapp.webhook.verify.token", WA_VERIFY_TOKEN);
        valid.put("razorpay.webhook.secret", RZP_SECRET);
        valid.put("GOOGLE_TOKEN_ENCRYPTION_KEY", AES_KEY_B64);
        valid.put("GOOGLE_CLIENT_ID", "synthetic-google-client-id.apps.googleusercontent.com");
        valid.put("GOOGLE_CLIENT_SECRET", "synthetic-google-client-secret-value");
        valid.put("GOOGLE_REDIRECT_URI", "https://staging.example.test/oauth2/callback/google");
        valid.put("SUPABASE_URL", "https://staging-project.supabase.co");
        valid.put("SUPABASE_SERVICE_ROLE_KEY", "synthetic-supabase-service-role-key");

        try (AnnotationConfigApplicationContext ok = bootLazyProd(valid)) {
            assertTrue(ok.getDefaultListableBeanFactory().containsSingleton("tokenSecretsValidator"));
        }

        // Missing REPORT_TOKEN_SECRET fails eagerly
        Map<String, Object> missing = new LinkedHashMap<>(valid);
        missing.remove("REPORT_TOKEN_SECRET");
        assertThrows(BeanCreationException.class, () -> bootLazyProd(missing));

        // Reusing MEETING_TOKEN_SECRET as REPORT_TOKEN_SECRET fails eagerly
        Map<String, Object> reused = new LinkedHashMap<>(valid);
        reused.put("REPORT_TOKEN_SECRET", MEET_KEY);
        assertThrows(BeanCreationException.class, () -> bootLazyProd(reused));

        // REPORT_TOKEN_SECRET_PREVIOUS equal to REPORT_TOKEN_SECRET fails eagerly
        Map<String, Object> samePrev = new LinkedHashMap<>(valid);
        samePrev.put("REPORT_TOKEN_SECRET_PREVIOUS", REPORT_KEY);
        assertThrows(BeanCreationException.class, () -> bootLazyProd(samePrev));
    }

    private AnnotationConfigApplicationContext bootLazyProd(Map<String, Object> props) {
        AnnotationConfigApplicationContext ctx = new AnnotationConfigApplicationContext();
        MockEnvironment env = new MockEnvironment();
        env.setActiveProfiles("prod");
        env.getPropertySources().addFirst(new MapPropertySource("test", props));
        ctx.setEnvironment(env);
        ctx.addBeanFactoryPostProcessor(new LazyInitializationBeanFactoryPostProcessor());
        ctx.register(TokenSecretsValidator.class);
        ctx.refresh();
        return ctx;
    }

    // =========================================================================
    // P27R-MED-01, MED-02, LOW-01, LOW-02, LOW-04
    // =========================================================================

    @Test
    void maxUploadSizeExceededReturns413WithSafeMessage() {
        ValidationExceptionHandler handler = new ValidationExceptionHandler();
        ResponseEntity<Map<String, Object>> resp = handler.handleMaxUploadSize(
                new MaxUploadSizeExceededException(10L * 1024L * 1024L));
        assertEquals(HttpStatus.PAYLOAD_TOO_LARGE, resp.getStatusCode());
        assertEquals("PAYLOAD_TOO_LARGE", resp.getBody().get("error"));
    }

    @Test
    void postCommitSigningOutageReturns200WithNullSignedUrlAndDoesNotDeleteBlob() {
        Appointment a = appt(50L, "KC-SIGN50", "p@example.test", "9876543210", "BOOKED");
        String token = reportAccessService.generatePatientReportToken(a);
        when(appointmentRepository.findById(50L)).thenReturn(Optional.of(a));
        when(appointmentRepository.findByIdForUpdate(50L)).thenReturn(Optional.of(a));
        when(storageService.isConfigured()).thenReturn(true);
        when(storageService.getMedicalReportsBucket()).thenReturn("medical-reports");
        when(reportRepository.countByAppointmentIdAndStatus(50L, "ACTIVE")).thenReturn(0L);
        when(reportRepository.save(any())).thenAnswer(inv -> inv.getArgument(0));
        // Simulate transient signing outage AFTER upload and DB commit!
        when(storageService.createSignedUrl(eq("medical-reports"), anyString(), eq(300)))
                .thenThrow(new IllegalStateException("signing down"));

        MedicalReportController ctrl = buildReportController();
        MockMultipartFile pdf = new MockMultipartFile("files", "ok.pdf", "application/pdf", pdfBytes());
        ResponseEntity<?> resp = ctrl.uploadReports(50L, new MultipartFile[]{pdf}, token);

        assertEquals(HttpStatus.OK, resp.getStatusCode());
        MedicalReportListResponseDTO body = (MedicalReportListResponseDTO) resp.getBody();
        assertNotNull(body);
        assertEquals(1, body.getReports().size());
        assertNull(body.getReports().get(0).getSignedUrl());
        assertEquals(0, body.getReports().get(0).getExpiresInSeconds());
        // Must NEVER delete committed object when signing fails!
        verify(storageService, never()).deleteObject(anyString(), anyString());

        // Later refresh succeeds once signing recovers
        AppointmentReport persisted = AppointmentReport.builder()
                .reportId(body.getReports().get(0).getReportId())
                .appointmentId(50L)
                .storageBucket("medical-reports")
                .objectKey("appointments/KC-SIGN50/11111111-1111-1111-1111-111111111111.pdf")
                .displayFilename("ok.pdf")
                .contentType("application/pdf")
                .byteSize((long) pdfBytes().length)
                .uploadedByRole("PATIENT")
                .uploadedBySubject("patient:KC-SIGN50")
                .status("ACTIVE")
                .createdAt(LocalDateTime.now())
                .build();
        when(reportRepository.findByReportIdAndAppointmentIdAndStatus(persisted.getReportId(), 50L, "ACTIVE"))
                .thenReturn(Optional.of(persisted));
        when(storageService.createSignedUrl(eq("medical-reports"), eq(persisted.getObjectKey()), eq(300)))
                .thenReturn("https://clinic.supabase.co/storage/v1/object/sign/fresh");
        ResponseEntity<?> refreshed = ctrl.refreshReportSignedUrl(50L, persisted.getReportId(), token);
        assertEquals(HttpStatus.OK, refreshed.getStatusCode());
        assertEquals(300, ((MedicalReportResponseDTO) refreshed.getBody()).getExpiresInSeconds());
    }

    @Test
    void supabaseStorageRejectsArbitraryExternalSignedUrlOrigin() {
        RestTemplate rt = mock(RestTemplate.class);
        SupabaseStorageService svc = new SupabaseStorageService(
                SUPABASE_URL, SERVICE_KEY, "medical-reports", "doctor-images", rt);

        when(rt.exchange(anyString(), eq(HttpMethod.POST), any(), eq(Map.class)))
                .thenReturn(ResponseEntity.ok(Map.of("signedURL", "https://evil.example.com/steal")));
        assertThrows(IllegalStateException.class,
                () -> svc.createSignedUrl("medical-reports", "appointments/KC-1/a.pdf", 300));

        when(rt.exchange(anyString(), eq(HttpMethod.POST), any(), eq(Map.class)))
                .thenReturn(ResponseEntity.ok(Map.of("signedURL", "http://clinic.supabase.co/insecure")));
        assertThrows(IllegalStateException.class,
                () -> svc.createSignedUrl("medical-reports", "appointments/KC-1/a.pdf", 300));
    }

    @Test
    void cancelledAppointmentBlocksNewUploadsWith409AndFkDeleteReturns409() {
        Appointment cancelled = appt(60L, "KC-CAN60", "p@example.test", "9876543210", "CANCELLED");
        String token = reportAccessService.generatePatientReportToken(cancelled);
        when(appointmentRepository.findById(60L)).thenReturn(Optional.of(cancelled));
        when(reportRepository.findByAppointmentIdAndStatusOrderByCreatedAtAsc(60L, "ACTIVE"))
                .thenReturn(List.of());

        MedicalReportController ctrl = buildReportController();
        MockMultipartFile pdf = new MockMultipartFile("files", "late.pdf", "application/pdf", pdfBytes());
        assertEquals(HttpStatus.CONFLICT, ctrl.uploadReports(60L, new MultipartFile[]{pdf}, token).getStatusCode());
        verify(storageService, never()).uploadPrivateObject(anyString(), anyString(), any(), anyString());

        // Read-only history view remains allowed on cancelled appointment
        assertEquals(HttpStatus.OK, ctrl.listReports(60L, token).getStatusCode());

        // FK ON DELETE RESTRICT maps to clean 409 without leaking SQL internals
        doThrow(new DataIntegrityViolationException("fk_appointment_reports_appointment SQL detail"))
                .when(appointmentService).deleteAppointment(60L);
        AppointmentController apptCtrl = new AppointmentController(appointmentService, meetingAccessService);
        ResponseEntity<?> deleteResp = apptCtrl.deleteAppointment(60L);
        assertEquals(HttpStatus.CONFLICT, deleteResp.getStatusCode());
        assertFalse(deleteResp.getBody().toString().contains("fk_appointment_reports"));
        assertFalse(deleteResp.getBody().toString().contains("SQL"));
    }
}
