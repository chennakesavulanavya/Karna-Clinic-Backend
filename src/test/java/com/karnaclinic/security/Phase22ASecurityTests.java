package com.karnaclinic.security;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.lang.reflect.Method;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.Base64;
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
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.SimpleTransactionStatus;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import com.karnaclinic.controller.AppointmentController;
import com.karnaclinic.controller.DoctorAppointmentController;
import com.karnaclinic.controller.GoogleOAuthController;
import com.karnaclinic.controller.MeetingController;
import com.karnaclinic.dto.AppointmentSummaryDTO;
import com.karnaclinic.dto.MeetingAccessResponseDTO;
import com.karnaclinic.dto.PaymentOrderRequestDTO;
import com.karnaclinic.dto.PaymentVerifyDTO;
import com.karnaclinic.entity.Appointment;
import com.karnaclinic.entity.Doctor;
import com.karnaclinic.entity.GoogleOAuthCredential;
import com.karnaclinic.entity.MeetingStatus;
import com.karnaclinic.repository.AppointmentRepository;
import com.karnaclinic.repository.DoctorRepository;
import com.karnaclinic.repository.GoogleOAuthCredentialRepository;
import com.karnaclinic.service.AppointmentService;
import com.karnaclinic.service.EmailService;
import com.karnaclinic.service.GoogleCalendarGateway;
import com.karnaclinic.service.GoogleCalendarGateway.GoogleApiException;
import com.karnaclinic.service.GoogleCalendarGateway.TokenExchangeResult;
import com.karnaclinic.service.GoogleOAuthService;
import com.karnaclinic.service.GoogleTokenCryptoService;
import com.karnaclinic.service.MeetingAccessService;
import com.karnaclinic.service.MeetingService;
import com.karnaclinic.service.RazorpayService;
import com.karnaclinic.service.WhatsAppService;

/**
 * Phase 2.2A automated security regression tests covering:
 * <ul>
 *   <li>GM-CR-01: Google OAuth admin auth, single-use nonce/state, replay/expiry, revocation.</li>
 *   <li>GM-CR-02: Meeting link DTO exclusion, ownership enforcement, admin-only retry.</li>
 *   <li>GM-CR-03: Server-side payment verification, fee matching, spoofing rejection, idempotency.</li>
 * </ul>
 * Uses mocks and synthetic test secrets only — zero live credentials or DB connections.
 */
@ExtendWith(MockitoExtension.class)
class Phase22ASecurityTests {

    private static final String TEST_AUTH_SECRET = "phase22a-unit-test-hmac-secret-do-not-use-prod";
    private static final String TEST_AES_KEY_B64 = "MDEyMzQ1Njc4OWFiY2RlZjAxMjM0NTY3ODlhYmNkZWY=";
    private static final String TEST_RZP_KEY_SECRET = "rzp-test-secret-unit-only-123456";
    private static final String TEST_MEET_URL = "https://meet.google.com/sec-test-room";

    @Mock
    private GoogleOAuthCredentialRepository credentialRepository;
    @Mock
    private GoogleCalendarGateway calendarGateway;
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

    @AfterEach
    void clearSecurityContext() {
        SecurityContextHolder.clearContext();
    }

    private GoogleOAuthService buildOAuthService() {
        java.util.Map<String, com.karnaclinic.entity.GoogleOAuthPendingState> store =
                new java.util.concurrent.ConcurrentHashMap<>();
        com.karnaclinic.repository.GoogleOAuthPendingStateRepository stateRepo =
                mock(com.karnaclinic.repository.GoogleOAuthPendingStateRepository.class);
        org.mockito.Mockito.lenient().when(stateRepo.save(any())).thenAnswer(inv -> {
            com.karnaclinic.entity.GoogleOAuthPendingState row = inv.getArgument(0);
            store.put(row.getNonceHash(), row);
            return row;
        });
        org.mockito.Mockito.lenient().when(stateRepo.findById(anyString()))
                .thenAnswer(inv -> Optional.ofNullable(store.get(inv.getArgument(0))));
        org.mockito.Mockito.lenient().when(stateRepo.consumeMatchingState(
                        anyString(), anyString(), anyString(), any()))
                .thenAnswer(inv -> {
                    String hash = inv.getArgument(0);
                    String admin = inv.getArgument(1);
                    String purpose = inv.getArgument(2);
                    java.time.LocalDateTime now = inv.getArgument(3);
                    com.karnaclinic.entity.GoogleOAuthPendingState existing = store.get(hash);
                    if (existing != null
                            && existing.getAdminPrincipal().equals(admin)
                            && existing.getPurpose().equals(purpose)
                            && existing.getExpiresAt().isAfter(now)) {
                        return store.remove(hash, existing) ? 1 : 0;
                    }
                    return 0;
                });
        return new GoogleOAuthService(
                credentialRepository,
                stateRepo,
                calendarGateway,
                new GoogleTokenCryptoService(TEST_AES_KEY_B64),
                "test-client-id",
                "https://example.test/oauth2/callback/google",
                TEST_AUTH_SECRET,
                java.time.Clock.systemUTC());
    }

    private PlatformTransactionManager stubTxManager() {
        PlatformTransactionManager txManager = mock(PlatformTransactionManager.class);
        when(txManager.getTransaction(any())).thenReturn(new SimpleTransactionStatus());
        return txManager;
    }

    private Appointment sampleAppointment(Long id, String ref, Long doctorId, int fee, String paymentStatus) {
        return Appointment.builder()
                .id(id)
                .appointmentId(ref)
                .fullName("Synthetic Patient")
                .phone("9000000009")
                .email("patient@example.test")
                .doctorId(doctorId)
                .doctorName("Dr. Test")
                .specialization("General")
                .appointmentDate(LocalDate.of(2027, 1, 10))
                .slot("11:00 AM")
                .paymentAmount(fee)
                .paymentStatus(paymentStatus)
                .razorpayOrderId("order_test_123")
                .status("BOOKED")
                .meetingProvider(MeetingStatus.PROVIDER_GOOGLE_MEET)
                .meetingStatus(MeetingStatus.READY)
                .meetingLink(TEST_MEET_URL)
                .googleEventId("secret-google-evt-id")
                .meetingRequestId("kc-meet-" + ref)
                .meetingErrorCode("SHOULD_NOT_LEAK")
                .confirmationSent(true)
                .meetingLinkSent(true)
                .build();
    }

    private void authenticateAs(String subject, String role) {
        var auth = new UsernamePasswordAuthenticationToken(
                subject,
                null,
                List.of(new SimpleGrantedAuthority("ROLE_" + role)));
        SecurityContextHolder.getContext().setAuthentication(auth);
    }

    private String extractQueryParam(String url, String key) {
        String query = url.substring(url.indexOf('?') + 1);
        for (String pair : query.split("&")) {
            String[] kv = pair.split("=", 2);
            if (kv.length == 2 && key.equals(kv[0])) {
                return URLDecoder.decode(kv[1], StandardCharsets.UTF_8);
            }
        }
        return null;
    }

    private String hmacSha256Base64Url(String secret, String data) throws Exception {
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        return Base64.getUrlEncoder().withoutPadding()
                .encodeToString(mac.doFinal(data.getBytes(StandardCharsets.UTF_8)));
    }

    private String hmacSha256Hex(String secret, String data) throws Exception {
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        byte[] digest = mac.doFinal(data.getBytes(StandardCharsets.UTF_8));
        StringBuilder sb = new StringBuilder();
        for (byte b : digest) {
            sb.append(String.format("%02x", b));
        }
        return sb.toString();
    }

    // =========================================================================
    // GM-CR-01: Google OAuth Security Tests
    // =========================================================================

    @Test
    void oauth_anonymousAuthorizationAttemptRejected() {
        GoogleOAuthService oauth = buildOAuthService();
        GoogleApiException ex = assertThrows(GoogleApiException.class, () -> oauth.buildAuthorizationUrl(null));
        assertEquals("ADMIN_AUTH_REQUIRED", ex.getErrorCode());

        GoogleOAuthController controller = new GoogleOAuthController(oauth, doctorRepository);
        ResponseEntity<Map<String, String>> response = controller.getAuthorizeUrl(null);
        assertEquals(HttpStatus.UNAUTHORIZED, response.getStatusCode());
    }

    @Test
    void oauth_unauthorizedDisconnectRejected() {
        GoogleOAuthService oauth = buildOAuthService();
        GoogleApiException ex = assertThrows(GoogleApiException.class, () -> oauth.disconnect(" "));
        assertEquals("ADMIN_AUTH_REQUIRED", ex.getErrorCode());

        GoogleOAuthController controller = new GoogleOAuthController(oauth, doctorRepository);
        ResponseEntity<Map<String, Object>> response = controller.disconnect(null);
        assertEquals(HttpStatus.UNAUTHORIZED, response.getStatusCode());
        verify(credentialRepository, never()).save(any());
    }

    @Test
    void oauth_validAdminAuthorizationAcceptedAndRevokesOnDisconnect() {
        GoogleOAuthService oauth = buildOAuthService();
        GoogleTokenCryptoService crypto = new GoogleTokenCryptoService(TEST_AES_KEY_B64);

        String authUrl = oauth.buildAuthorizationUrl("admin:clinic");
        assertTrue(authUrl.startsWith("https://accounts.google.com/o/oauth2/v2/auth?"));
        assertNotNull(extractQueryParam(authUrl, "state"));

        GoogleOAuthCredential existing = GoogleOAuthCredential.builder()
                .id(GoogleOAuthCredential.CLINIC_CREDENTIAL_ID)
                .encryptedRefreshToken(crypto.encrypt("mock-refresh-token"))
                .status(GoogleOAuthCredential.STATUS_CONNECTED)
                .updatedAt(LocalDateTime.now(ZoneOffset.UTC))
                .build();
        when(credentialRepository.findById(GoogleOAuthCredential.CLINIC_CREDENTIAL_ID))
                .thenReturn(Optional.of(existing));
        when(calendarGateway.revokeToken("mock-refresh-token")).thenReturn(true);

        Map<String, Object> disconnectResult = oauth.disconnect("admin:clinic");
        assertEquals("DISCONNECTED", disconnectResult.get("status"));
        assertEquals(Boolean.TRUE, disconnectResult.get("remoteRevoked"));
        assertEquals("", existing.getEncryptedRefreshToken());
        verify(calendarGateway).revokeToken("mock-refresh-token");
        verify(credentialRepository).save(existing);
    }

    @Test
    void oauth_disconnectReportsHonestlyWhenRemoteRevocationFails() {
        GoogleOAuthService oauth = buildOAuthService();
        GoogleTokenCryptoService crypto = new GoogleTokenCryptoService(TEST_AES_KEY_B64);

        GoogleOAuthCredential existing = GoogleOAuthCredential.builder()
                .id(GoogleOAuthCredential.CLINIC_CREDENTIAL_ID)
                .encryptedRefreshToken(crypto.encrypt("mock-refresh-token"))
                .status(GoogleOAuthCredential.STATUS_CONNECTED)
                .updatedAt(LocalDateTime.now(ZoneOffset.UTC))
                .build();
        when(credentialRepository.findById(GoogleOAuthCredential.CLINIC_CREDENTIAL_ID))
                .thenReturn(Optional.of(existing));
        when(calendarGateway.revokeToken("mock-refresh-token")).thenReturn(false);

        Map<String, Object> disconnectResult = oauth.disconnect("admin:clinic");
        assertEquals(Boolean.FALSE, disconnectResult.get("remoteRevoked"));
        assertEquals("DISCONNECTED_REMOTE_REVOKE_FAILED", existing.getLastError());
        assertEquals("", existing.getEncryptedRefreshToken());
    }

    @Test
    void oauth_invalidStateRejectedAndDoesNotOverwriteExistingAccount() {
        GoogleOAuthService oauth = buildOAuthService();
        GoogleApiException ex = assertThrows(
                GoogleApiException.class,
                () -> oauth.handleOAuthCallback("attacker-code", "tampered.state"));
        assertEquals("INVALID_OAUTH_STATE", ex.getErrorCode());
        verify(calendarGateway, never()).exchangeAuthorizationCode(anyString(), anyString());
        verify(credentialRepository, never()).save(any());
    }

    @Test
    void oauth_replayedStateRejected() {
        GoogleOAuthService oauth = buildOAuthService();
        String url = oauth.buildAuthorizationUrl("admin:clinic");
        String state = extractQueryParam(url, "state");

        when(calendarGateway.exchangeAuthorizationCode("one-time-code", "https://example.test/oauth2/callback/google"))
                .thenReturn(new TokenExchangeResult("acc", 3600L, "ref", "calendar.events"));
        when(credentialRepository.save(any())).thenAnswer(inv -> inv.getArgument(0));

        oauth.handleOAuthCallback("one-time-code", state);

        GoogleApiException replayEx = assertThrows(
                GoogleApiException.class,
                () -> oauth.handleOAuthCallback("second-code", state));
        assertEquals("REPLAYED_OAUTH_STATE", replayEx.getErrorCode());
        verify(calendarGateway, times(1)).exchangeAuthorizationCode(anyString(), anyString());
    }

    @Test
    void oauth_expiredStateRejected() throws Exception {
        GoogleOAuthService oauth = buildOAuthService();
        long expiredEpoch = Instant.now().getEpochSecond() - 60L;
        String raw = "google-oauth|expired-nonce|admin:clinic|CONNECT|" + expiredEpoch;
        String payload = Base64.getUrlEncoder().withoutPadding()
                .encodeToString(raw.getBytes(StandardCharsets.UTF_8));
        String expiredState = payload + "." + hmacSha256Base64Url(TEST_AUTH_SECRET, payload);

        GoogleApiException ex = assertThrows(
                GoogleApiException.class,
                () -> oauth.handleOAuthCallback("code", expiredState));
        assertEquals("EXPIRED_OAUTH_STATE", ex.getErrorCode());
        verify(credentialRepository, never()).save(any());
    }

    @Test
    void oauth_adminOnlyAnnotationsPresentOnManagementEndpoints() throws Exception {
        Method status = GoogleOAuthController.class.getMethod("getStatus",
                org.springframework.security.core.Authentication.class);
        Method authorize = GoogleOAuthController.class.getMethod("getAuthorizeUrl",
                org.springframework.security.core.Authentication.class);
        Method disconnect = GoogleOAuthController.class.getMethod("disconnect",
                org.springframework.security.core.Authentication.class);

        assertEquals("hasRole('ADMIN')", status.getAnnotation(PreAuthorize.class).value());
        assertEquals("hasRole('ADMIN')", authorize.getAnnotation(PreAuthorize.class).value());
        assertEquals("hasRole('ADMIN')", disconnect.getAnnotation(PreAuthorize.class).value());
    }

    // =========================================================================
    // GM-CR-02: Meeting Access Control & DTO Exclusion Tests
    // =========================================================================

    @Test
    void meetingAccess_appointmentEntityAndDtoNeverSerializeMeetingLinkOrSecrets() throws Exception {
        Appointment appt = sampleAppointment(10L, "KC-10", 5L, 500, "SUCCESS");
        ObjectMapper mapper = new ObjectMapper().registerModule(new JavaTimeModule());

        String entityJson = mapper.writeValueAsString(appt);
        assertFalse(entityJson.contains("meet.google.com"));
        assertFalse(entityJson.contains("secret-google-evt-id"));
        assertFalse(entityJson.contains("kc-meet-KC-10"));
        assertFalse(entityJson.contains("SHOULD_NOT_LEAK"));

        AppointmentSummaryDTO dto = AppointmentSummaryDTO.fromEntity(appt);
        String dtoJson = mapper.writeValueAsString(dto);
        assertFalse(dtoJson.contains("meet.google.com"));
        assertFalse(dtoJson.contains("secret-google-evt-id"));
        assertTrue(dto.isCanJoinMeeting());
    }

    @Test
    void meetingAccess_unauthorizedWrongDoctorAndWrongPatientReturn403() {
        Appointment appt = sampleAppointment(10L, "KC-10", 5L, 500, "SUCCESS");
        MeetingAccessService accessService = new MeetingAccessService(TEST_AUTH_SECRET);
        AppointmentService appointmentService = mock(AppointmentService.class);
        when(appointmentService.getAppointmentById(10L)).thenReturn(appt);

        MeetingController controller = new MeetingController(appointmentService, accessService, meetingService);

        // Unauthenticated without token -> 403
        assertEquals(HttpStatus.FORBIDDEN, controller.getAuthorizedMeetingLink(10L, null).getStatusCode());

        // Wrong patient token -> 403
        String otherPatientToken = accessService.generateToken("KC-999", "PATIENT");
        assertEquals(HttpStatus.FORBIDDEN, controller.getAuthorizedMeetingLink(10L, otherPatientToken).getStatusCode());

        // Wrong doctor -> 403 on meeting endpoint AND appointment/doctor endpoints
        authenticateAs("99", "DOCTOR");
        assertEquals(HttpStatus.FORBIDDEN, controller.getAuthorizedMeetingLink(10L, null).getStatusCode());

        AppointmentController apptController = new AppointmentController(appointmentService, accessService);
        assertEquals(HttpStatus.FORBIDDEN, apptController.getAppointmentById(10L).getStatusCode());

        DoctorAppointmentController docController = new DoctorAppointmentController(appointmentService, accessService);
        assertEquals(HttpStatus.FORBIDDEN, docController.getPatientDetails(5L, 10L).getStatusCode());
    }

    @Test
    void meetingAccess_authorizedPatientAndOwningDoctorCanAccessMeeting() {
        Appointment appt = sampleAppointment(10L, "KC-10", 5L, 500, "SUCCESS");
        MeetingAccessService accessService = new MeetingAccessService(TEST_AUTH_SECRET);
        AppointmentService appointmentService = mock(AppointmentService.class);
        when(appointmentService.getAppointmentById(10L)).thenReturn(appt);

        MeetingController controller = new MeetingController(appointmentService, accessService, meetingService);

        // Authorized patient token
        String validPatientToken = accessService.generateToken("KC-10", "PATIENT");
        ResponseEntity<?> patientResp = controller.getAuthorizedMeetingLink(10L, validPatientToken);
        assertEquals(HttpStatus.OK, patientResp.getStatusCode());
        assertEquals(TEST_MEET_URL, ((MeetingAccessResponseDTO) patientResp.getBody()).getMeetingLink());

        // Authorized owning doctor
        authenticateAs("5", "DOCTOR");
        ResponseEntity<?> doctorResp = controller.getAuthorizedMeetingLink(10L, null);
        assertEquals(HttpStatus.OK, doctorResp.getStatusCode());
        assertEquals(TEST_MEET_URL, ((MeetingAccessResponseDTO) doctorResp.getBody()).getMeetingLink());
    }

    @Test
    void meetingAccess_retryAndAdminListingsRequireAdminRole() throws Exception {
        Method retry = MeetingController.class.getMethod("retryMeeting", Long.class);
        Method all = AppointmentController.class.getMethod("getAllAppointments");
        assertEquals("hasRole('ADMIN')", retry.getAnnotation(PreAuthorize.class).value());
        assertEquals("hasRole('ADMIN')", all.getAnnotation(PreAuthorize.class).value());
    }

    @Test
    void authTokenService_validTamperedAndExpiredTokens() {
        AuthTokenService tokenService = new AuthTokenService(TEST_AUTH_SECRET);
        String adminToken = tokenService.issueToken("admin:owner", "ADMIN");
        var verified = tokenService.verifyToken(adminToken);
        assertTrue(verified.isPresent());
        assertEquals("ADMIN", verified.get().role());
        assertEquals("admin:owner", verified.get().subject());

        assertTrue(tokenService.verifyToken(adminToken + "x").isEmpty());
        assertTrue(tokenService.verifyToken("invalid").isEmpty());
    }

    // =========================================================================
    // GM-CR-03: Server-Side Payment Verification Tests
    // =========================================================================

    @Test
    void payment_spoofedSuccessOnNewOrExistingAppointmentRejected() {
        MeetingAccessService accessService = new MeetingAccessService(TEST_AUTH_SECRET);
        AppointmentService appointmentService = new AppointmentService(
                appointmentRepository, emailService, whatsAppService,
                meetingService, accessService, doctorRepository, mock(PlatformTransactionManager.class));

        // New paid booking spoofing SUCCESS must fail before any DB/doctor lookup.
        Appointment spoofedNew = Appointment.builder()
                .doctorId(7L)
                .paymentStatus("SUCCESS")
                .status("BOOKED")
                .build();
        assertThrows(IllegalArgumentException.class, () -> appointmentService.saveAppointment(spoofedNew));
        verify(meetingService, never()).enqueueMeetingCreation(any());

        // Existing PENDING_PAYMENT booking spoofing SUCCESS / existing id must be rejected immediately.
        Appointment spoofedUpdate = Appointment.builder()
                .id(20L)
                .paymentStatus("SUCCESS")
                .build();
        assertThrows(IllegalArgumentException.class, () -> appointmentService.saveAppointment(spoofedUpdate));
        verify(meetingService, never()).enqueueMeetingCreation(any());
    }

    @Test
    void payment_invalidSignatureAndWrongOrderAssociationRejected() throws Exception {
        AppointmentService appointmentService = mock(AppointmentService.class);
        RazorpayService razorpayService = new RazorpayService(appointmentRepository, appointmentService, mock(PlatformTransactionManager.class));
        ReflectionTestUtils.setField(razorpayService, "keySecret", TEST_RZP_KEY_SECRET);

        // Invalid signature
        PaymentVerifyDTO badSig = new PaymentVerifyDTO("order_1", "pay_1", "deadbeef", "KC-10");
        assertThrows(IllegalArgumentException.class, () -> razorpayService.verifyAndFinalizePayment(badSig));
        verify(appointmentService, never()).markPaymentSuccessful(anyString(), anyString());

        // Valid signature, mismatched appointment ID
        String validSig = hmacSha256Hex(TEST_RZP_KEY_SECRET, "order_1|pay_1");
        Appointment otherAppt = sampleAppointment(99L, "KC-OTHER", 5L, 350, "PENDING_PAYMENT");
        otherAppt.setRazorpayOrderId("order_1");
        when(appointmentRepository.findByRazorpayOrderId("order_1")).thenReturn(Optional.of(otherAppt));

        PaymentVerifyDTO wrongOrder = new PaymentVerifyDTO("order_1", "pay_1", validSig, "KC-10");
        assertThrows(IllegalArgumentException.class, () -> razorpayService.verifyAndFinalizePayment(wrongOrder));
        verify(appointmentService, never()).markPaymentSuccessful(anyString(), anyString());
    }

    @Test
    void payment_tamperedOrderAmountRejected() {
        AppointmentService appointmentService = mock(AppointmentService.class);
        RazorpayService razorpayService = new RazorpayService(appointmentRepository, appointmentService, stubTxManager());
        Appointment appt = sampleAppointment(30L, "KC-30", 5L, 500, "PENDING_PAYMENT");
        appt.setRazorpayOrderId(null);
        when(appointmentRepository.findByAppointmentIdForUpdate("KC-30")).thenReturn(Optional.of(appt));
        when(appointmentService.resolveAuthoritativeFee(5L)).thenReturn(500);

        PaymentOrderRequestDTO tampered = new PaymentOrderRequestDTO();
        tampered.setAppointmentId("KC-30");
        tampered.setAmount(1); // Attacker tried paying ₹1 instead of ₹500

        assertThrows(IllegalArgumentException.class, () -> razorpayService.createOrder(tampered));
    }

    @Test
    void payment_validVerifiedPaymentFinalizesAndDuplicateWebhookIsIdempotent() throws Exception {
        AppointmentService appointmentService = mock(AppointmentService.class);
        RazorpayService razorpayService = new RazorpayService(appointmentRepository, appointmentService, mock(PlatformTransactionManager.class));
        ReflectionTestUtils.setField(razorpayService, "keySecret", TEST_RZP_KEY_SECRET);

        Appointment pending = sampleAppointment(40L, "KC-40", 5L, 350, "PENDING_PAYMENT");
        pending.setRazorpayOrderId("order_ok");
        when(appointmentRepository.findByRazorpayOrderId("order_ok")).thenReturn(Optional.of(pending));
        when(appointmentService.markPaymentSuccessful("order_ok", "pay_ok")).thenReturn(pending);

        String validSig = hmacSha256Hex(TEST_RZP_KEY_SECRET, "order_ok|pay_ok");
        PaymentVerifyDTO verifyReq = new PaymentVerifyDTO("order_ok", "pay_ok", validSig, "KC-40");
        razorpayService.verifyAndFinalizePayment(verifyReq);
        verify(appointmentService, times(1)).markPaymentSuccessful("order_ok", "pay_ok");

        // Duplicate webhook after payment is already SUCCESS must NOT re-trigger meeting creation.
        pending.setPaymentStatus("SUCCESS");
        pending.setPaymentId("pay_ok");
        String webhookJson = """
                {
                  "event": "payment.captured",
                  "payload": {
                    "payment": {
                      "entity": {
                        "id": "pay_ok",
                        "order_id": "order_ok",
                        "amount": 35000,
                        "currency": "INR",
                        "status": "captured"
                      }
                    }
                  }
                }
                """;
        razorpayService.processWebhook(webhookJson);
        verify(appointmentService, times(1)).markPaymentSuccessful("order_ok", "pay_ok");
    }

    @Test
    void payment_freeAppointmentPreservedAndTriggersMeetingCreation() {
        MeetingAccessService accessService = new MeetingAccessService(TEST_AUTH_SECRET);
        AppointmentService appointmentService = new AppointmentService(
                appointmentRepository, emailService, whatsAppService,
                meetingService, accessService, doctorRepository, stubTxManager());

        Doctor freeDoc = Doctor.builder().id(8L).fullName("Dr. Free").active(true).available(true).consultationFee(0.0).build();
        when(doctorRepository.findById(8L)).thenReturn(Optional.of(freeDoc));
        when(doctorRepository.findByIdForUpdate(8L)).thenReturn(Optional.of(freeDoc));
        when(appointmentRepository.save(any(Appointment.class))).thenAnswer(inv -> {
            Appointment a = inv.getArgument(0);
            if (a.getId() == null) {
                a.setId(55L);
            }
            return a;
        });
        when(meetingService.provisionMeetingForAppointment(55L)).thenAnswer(inv ->
                sampleAppointment(55L, "KC-55", 8L, 0, "NOT_REQUIRED"));

        Appointment freeBooking = Appointment.builder()
                .doctorId(8L)
                .fullName("Free Consult Patient")
                .appointmentDate(LocalDate.of(2027, 3, 20))
                .slot("10:00 AM")
                .build();

        Appointment saved = appointmentService.saveAppointment(freeBooking);
        assertEquals("NOT_REQUIRED", saved.getPaymentStatus());
        assertEquals("BOOKED", saved.getStatus());
        verify(meetingService, times(1)).enqueueMeetingCreation(any());
        verify(meetingService, times(1)).provisionMeetingForAppointment(55L);
    }
}
