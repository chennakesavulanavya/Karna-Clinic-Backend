package com.karnaclinic.security;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Base64;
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
import org.springframework.mock.env.MockEnvironment;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.SimpleTransactionStatus;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.karnaclinic.config.TokenSecretsValidator;
import com.karnaclinic.controller.PaymentController;
import com.karnaclinic.controller.WhatsAppWebhookController;
import com.karnaclinic.entity.AdminSettings;
import com.karnaclinic.entity.Appointment;
import com.karnaclinic.entity.Doctor;
import com.karnaclinic.entity.DoctorRole;
import com.karnaclinic.repository.AppointmentRepository;
import com.karnaclinic.repository.DoctorRepository;
import com.karnaclinic.service.AdminSettingsService;
import com.karnaclinic.service.AppointmentService;
import com.karnaclinic.service.MeetingAccessService;
import com.karnaclinic.service.PrescriptionAccessService;
import com.karnaclinic.service.RazorpayService;

/**
 * Phase 2.6B security regression tests covering:
 * <ul>
 *   <li>P23-HIGH-02: WhatsApp Meta {@code X-Hub-Signature-256} verification &amp; GET handshake.</li>
 *   <li>P23-HIGH-03: Razorpay raw-byte HMAC, currency/status/amount/order/out-of-order checks.</li>
 *   <li>P23-HIGH-05: {@code Doctor.active} enforcement, {@code v2} claims ({@code iss}/{@code aud}/{@code jti}).</li>
 *   <li>P25-MED-04: Secret separation, rotation grace keys, legacy capability verification, startup guard.</li>
 * </ul>
 */
@ExtendWith(MockitoExtension.class)
class Phase26BWebhookAuthSecurityTests {

    private static final String WA_VERIFY_TOKEN = "test-wa-verify-token-only";
    private static final String WA_APP_SECRET = "test-meta-app-secret-for-hmac-verification-1234";
    private static final String RZP_WEBHOOK_SECRET = "test-rzp-webhook-secret-for-hmac-123456";
    private static final String AUTH_SECRET_CURRENT = "auth-token-secret-current-32-bytes-minimum!!";
    private static final String AUTH_SECRET_PREV = "auth-token-secret-previous-32-bytes-minimum!";
    private static final String OAUTH_SECRET = "oauth-state-secret-distinct-32-bytes-min!!!!";
    private static final String MEET_SECRET = "meeting-cap-secret-distinct-32-bytes-min!!!!";
    private static final String RX_SECRET = "rx-cap-secret-distinct-32-bytes-minimum!!!!!";
    private static final String LEGACY_SECRET = "legacy-cap-secret-for-rollout-32-bytes-min!!";

    @Mock
    private AppointmentRepository appointmentRepository;
    @Mock
    private AppointmentService appointmentService;
    @Mock
    private DoctorRepository doctorRepository;
    @Mock
    private AdminSettingsService adminSettingsService;

    @AfterEach
    void tearDown() {
        SecurityContextHolder.clearContext();
    }

    private String hmacHex(String secret, byte[] data) throws Exception {
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        byte[] digest = mac.doFinal(data);
        StringBuilder sb = new StringBuilder(64);
        for (byte b : digest) {
            sb.append(String.format("%02x", b));
        }
        return sb.toString();
    }

    private String signCustomToken(String secret, String rawPayload) throws Exception {
        String encoded = Base64.getUrlEncoder().withoutPadding()
                .encodeToString(rawPayload.getBytes(StandardCharsets.UTF_8));
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        String sig = Base64.getUrlEncoder().withoutPadding()
                .encodeToString(mac.doFinal(encoded.getBytes(StandardCharsets.UTF_8)));
        return encoded + "." + sig;
    }

    private PlatformTransactionManager mockTx() {
        PlatformTransactionManager tx = mock(PlatformTransactionManager.class);
        lenient().when(tx.getTransaction(any())).thenReturn(new SimpleTransactionStatus());
        return tx;
    }

    private RazorpayService buildRazorpayService() {
        RazorpayService rzp = new RazorpayService(appointmentRepository, appointmentService, mockTx());
        ReflectionTestUtils.setField(rzp, "webhookSecret", RZP_WEBHOOK_SECRET);
        return rzp;
    }

    private Appointment pendingAppt(String ref, String orderId, int amountInr) {
        return Appointment.builder()
                .id(10L)
                .appointmentId(ref)
                .razorpayOrderId(orderId)
                .paymentAmount(amountInr)
                .paymentStatus("PENDING_PAYMENT")
                .status("PENDING_PAYMENT")
                .build();
    }

    // =========================================================================
    // P23-HIGH-02: WhatsApp Webhook Security
    // =========================================================================

    @Test
    void whatsapp_validInvalidMissingMalformedAndModifiedSignatures() throws Exception {
        WhatsAppWebhookController controller = new WhatsAppWebhookController(
                WA_VERIFY_TOKEN, WA_APP_SECRET, new ObjectMapper());
        byte[] raw = "{\"entry\":[{\"changes\":[{\"value\":{\"statuses\":[{\"status\":\"delivered\"}]}}]}]}"
                .getBytes(StandardCharsets.UTF_8);
        String validHeader = "sha256=" + hmacHex(WA_APP_SECRET, raw);

        // Valid signature -> 200
        ResponseEntity<String> ok = controller.receiveWebhook(raw, validHeader);
        assertEquals(HttpStatus.OK, ok.getStatusCode());
        assertEquals("EVENT_RECEIVED", ok.getBody());

        // Missing -> 401
        assertEquals(HttpStatus.UNAUTHORIZED, controller.receiveWebhook(raw, null).getStatusCode());
        // Malformed -> 401
        assertEquals(HttpStatus.UNAUTHORIZED, controller.receiveWebhook(raw, "sha256=short").getStatusCode());
        assertEquals(HttpStatus.UNAUTHORIZED, controller.receiveWebhook(raw, hmacHex(WA_APP_SECRET, raw)).getStatusCode());
        // Invalid (signed with verify token instead of app secret!) -> 401
        String wrongKeyHeader = "sha256=" + hmacHex(WA_VERIFY_TOKEN, raw);
        assertEquals(HttpStatus.UNAUTHORIZED, controller.receiveWebhook(raw, wrongKeyHeader).getStatusCode());
        // Modified raw payload -> 401
        byte[] tampered = "{\"entry\":[{\"changes\":[{\"value\":{\"statuses\":[{\"status\":\"failed\"}]}}]}]}"
                .getBytes(StandardCharsets.UTF_8);
        assertEquals(HttpStatus.UNAUTHORIZED, controller.receiveWebhook(tampered, validHeader).getStatusCode());

        // Blank app secret fails closed even when verifyToken is present
        WhatsAppWebhookController noSecret = new WhatsAppWebhookController(
                WA_VERIFY_TOKEN, "", new ObjectMapper());
        assertEquals(HttpStatus.UNAUTHORIZED, noSecret.receiveWebhook(raw, wrongKeyHeader).getStatusCode());
    }

    @Test
    void whatsapp_getVerificationHandshakeUsesVerifyTokenSeparately() {
        WhatsAppWebhookController controller = new WhatsAppWebhookController(
                WA_VERIFY_TOKEN, WA_APP_SECRET, new ObjectMapper());
        assertEquals(HttpStatus.OK, controller.verifyWebhook("subscribe", WA_VERIFY_TOKEN, "ch-1").getStatusCode());
        assertEquals(HttpStatus.FORBIDDEN, controller.verifyWebhook("subscribe", WA_APP_SECRET, "ch-1").getStatusCode());
        assertEquals(HttpStatus.FORBIDDEN, controller.verifyWebhook("subscribe", null, "ch-1").getStatusCode());
        assertEquals(HttpStatus.FORBIDDEN, controller.verifyWebhook("unsubscribe", WA_VERIFY_TOKEN, "ch-1").getStatusCode());
    }

    // =========================================================================
    // P23-HIGH-03: Razorpay Webhook Security
    // =========================================================================

    @Test
    void razorpayWebhook_signatureValidationBeforeProcessing() throws Exception {
        RazorpayService rzp = buildRazorpayService();
        PaymentController controller = new PaymentController(rzp);
        byte[] raw = """
                {"event":"payment.captured","payload":{"payment":{"entity":{"id":"pay_1","order_id":"ord_1","amount":50000,"currency":"INR","status":"captured"}}}}
                """.getBytes(StandardCharsets.UTF_8);
        String validSig = hmacHex(RZP_WEBHOOK_SECRET, raw);

        // Missing -> 401
        assertEquals(HttpStatus.UNAUTHORIZED, controller.razorpayWebhook(raw, null).getStatusCode());
        // Invalid -> 401
        assertEquals(HttpStatus.UNAUTHORIZED, controller.razorpayWebhook(raw, "0".repeat(64)).getStatusCode());
        verify(appointmentRepository, never()).findByRazorpayOrderId(any());

        // Valid -> 200 and finalizes payment
        Appointment appt = pendingAppt("KC-W1", "ord_1", 500);
        when(appointmentRepository.findByRazorpayOrderId("ord_1")).thenReturn(Optional.of(appt));
        when(appointmentService.markPaymentSuccessful("ord_1", "pay_1")).thenReturn(appt);

        assertEquals(HttpStatus.OK, controller.razorpayWebhook(raw, validSig).getStatusCode());
        verify(appointmentService, times(1)).markPaymentSuccessful("ord_1", "pay_1");
    }

    @Test
    void razorpayWebhook_rejectsWrongCurrencyUncapturedWrongAmountAndUnknownOrder() throws Exception {
        RazorpayService rzp = buildRazorpayService();
        PaymentController controller = new PaymentController(rzp);

        String wrongCurrency = """
                {"event":"payment.captured","payload":{"payment":{"entity":{"id":"pay_1","order_id":"ord_1","amount":50000,"currency":"USD","status":"captured"}}}}
                """;
        byte[] b1 = wrongCurrency.getBytes(StandardCharsets.UTF_8);
        assertEquals(HttpStatus.BAD_REQUEST, controller.razorpayWebhook(b1, hmacHex(RZP_WEBHOOK_SECRET, b1)).getStatusCode());

        String uncaptured = """
                {"event":"payment.captured","payload":{"payment":{"entity":{"id":"pay_1","order_id":"ord_1","amount":50000,"currency":"INR","status":"authorized"}}}}
                """;
        byte[] b2 = uncaptured.getBytes(StandardCharsets.UTF_8);
        assertEquals(HttpStatus.BAD_REQUEST, controller.razorpayWebhook(b2, hmacHex(RZP_WEBHOOK_SECRET, b2)).getStatusCode());

        Appointment appt = pendingAppt("KC-W2", "ord_1", 500);
        when(appointmentRepository.findByRazorpayOrderId("ord_1")).thenReturn(Optional.of(appt));
        String wrongAmount = """
                {"event":"payment.captured","payload":{"payment":{"entity":{"id":"pay_1","order_id":"ord_1","amount":10000,"currency":"INR","status":"captured"}}}}
                """;
        byte[] b3 = wrongAmount.getBytes(StandardCharsets.UTF_8);
        assertEquals(HttpStatus.BAD_REQUEST, controller.razorpayWebhook(b3, hmacHex(RZP_WEBHOOK_SECRET, b3)).getStatusCode());

        when(appointmentRepository.findByRazorpayOrderId("ord_unknown")).thenReturn(Optional.empty());
        String unknownOrder = """
                {"event":"payment.captured","payload":{"payment":{"entity":{"id":"pay_1","order_id":"ord_unknown","amount":50000,"currency":"INR","status":"captured"}}}}
                """;
        byte[] b4 = unknownOrder.getBytes(StandardCharsets.UTF_8);
        assertEquals(HttpStatus.BAD_REQUEST, controller.razorpayWebhook(b4, hmacHex(RZP_WEBHOOK_SECRET, b4)).getStatusCode());

        verify(appointmentService, never()).markPaymentSuccessful(any(), any());
    }

    @Test
    void razorpayWebhook_duplicateOutOfOrderCancelledOrderCreatedAndRetry() throws Exception {
        RazorpayService rzp = buildRazorpayService();
        PaymentController controller = new PaymentController(rzp);

        // order.created MUST NOT mark paid
        String orderCreated = """
                {"event":"order.created","payload":{"order":{"entity":{"id":"ord_1","amount":50000,"currency":"INR"}}}}
                """;
        byte[] oc = orderCreated.getBytes(StandardCharsets.UTF_8);
        assertEquals(HttpStatus.OK, controller.razorpayWebhook(oc, hmacHex(RZP_WEBHOOK_SECRET, oc)).getStatusCode());
        verify(appointmentService, never()).markPaymentSuccessful(any(), any());

        // Already paid + duplicate payment.captured -> idempotent no-op
        Appointment paid = pendingAppt("KC-PAID", "ord_paid", 500);
        paid.setPaymentStatus("SUCCESS");
        paid.setPaymentId("pay_ok");
        when(appointmentRepository.findByRazorpayOrderId("ord_paid")).thenReturn(Optional.of(paid));
        String dupCapture = """
                {"event":"payment.captured","payload":{"payment":{"entity":{"id":"pay_ok","order_id":"ord_paid","amount":50000,"currency":"INR","status":"captured"}}}}
                """;
        byte[] dc = dupCapture.getBytes(StandardCharsets.UTF_8);
        assertEquals(HttpStatus.OK, controller.razorpayWebhook(dc, hmacHex(RZP_WEBHOOK_SECRET, dc)).getStatusCode());

        // Out-of-order payment.failed on SUCCESS -> does NOT overwrite SUCCESS
        when(appointmentRepository.findByRazorpayOrderIdForUpdate("ord_paid")).thenReturn(Optional.of(paid));
        String lateFail = """
                {"event":"payment.failed","payload":{"payment":{"entity":{"id":"pay_old","order_id":"ord_paid"}}}}
                """;
        byte[] lf = lateFail.getBytes(StandardCharsets.UTF_8);
        assertEquals(HttpStatus.OK, controller.razorpayWebhook(lf, hmacHex(RZP_WEBHOOK_SECRET, lf)).getStatusCode());
        assertEquals("SUCCESS", paid.getPaymentStatus());

        // Late capture on CANCELLED -> does NOT revive
        Appointment cancelled = pendingAppt("KC-CAN", "ord_can", 500);
        cancelled.setStatus("CANCELLED");
        when(appointmentRepository.findByRazorpayOrderId("ord_can")).thenReturn(Optional.of(cancelled));
        String cancelCapture = """
                {"event":"payment.captured","payload":{"payment":{"entity":{"id":"pay_late","order_id":"ord_can","amount":50000,"currency":"INR","status":"captured"}}}}
                """;
        byte[] cc = cancelCapture.getBytes(StandardCharsets.UTF_8);
        assertEquals(HttpStatus.OK, controller.razorpayWebhook(cc, hmacHex(RZP_WEBHOOK_SECRET, cc)).getStatusCode());
        verify(appointmentService, never()).markPaymentSuccessful("ord_can", "pay_late");

        // payment.failed on PENDING_PAYMENT marks FAILED, then retry payment.captured succeeds!
        Appointment retryable = pendingAppt("KC-RETRY", "ord_retry", 500);
        when(appointmentRepository.findByRazorpayOrderIdForUpdate("ord_retry")).thenReturn(Optional.of(retryable));
        when(appointmentRepository.findByRazorpayOrderId("ord_retry")).thenReturn(Optional.of(retryable));
        when(appointmentRepository.save(any())).thenAnswer(inv -> inv.getArgument(0));
        when(appointmentService.markPaymentSuccessful("ord_retry", "pay_2")).thenReturn(retryable);

        String fail1 = """
                {"event":"payment.failed","payload":{"payment":{"entity":{"id":"pay_1","order_id":"ord_retry"}}}}
                """;
        byte[] f1 = fail1.getBytes(StandardCharsets.UTF_8);
        assertEquals(HttpStatus.OK, controller.razorpayWebhook(f1, hmacHex(RZP_WEBHOOK_SECRET, f1)).getStatusCode());
        assertEquals("FAILED", retryable.getPaymentStatus());

        String cap2 = """
                {"event":"payment.captured","payload":{"payment":{"entity":{"id":"pay_2","order_id":"ord_retry","amount":50000,"currency":"INR","status":"captured"}}}}
                """;
        byte[] c2 = cap2.getBytes(StandardCharsets.UTF_8);
        assertEquals(HttpStatus.OK, controller.razorpayWebhook(c2, hmacHex(RZP_WEBHOOK_SECRET, c2)).getStatusCode());
        verify(appointmentService, times(1)).markPaymentSuccessful("ord_retry", "pay_2");
    }

    // =========================================================================
    // P23-HIGH-05: Doctor Active Enforcement & v2 Claims
    // =========================================================================

    @Test
    void authFilter_enforcesDoctorActiveDeletedRoleAndAdminLegacy() throws Exception {
        AuthTokenService tokenService = new AuthTokenService(AUTH_SECRET_CURRENT, AUTH_SECRET_PREV);
        BearerTokenAuthFilter filter = new BearerTokenAuthFilter(tokenService, doctorRepository, adminSettingsService);

        Doctor activeDoc = Doctor.builder().id(5L).active(true).role(DoctorRole.DOCTOR).build();
        Doctor inactiveDoc = Doctor.builder().id(6L).active(false).role(DoctorRole.DOCTOR).build();
        Doctor demotedDoc = Doctor.builder().id(7L).active(true).role(DoctorRole.DOCTOR).build();

        when(doctorRepository.findById(5L)).thenReturn(Optional.of(activeDoc));
        when(doctorRepository.findById(6L)).thenReturn(Optional.of(inactiveDoc));
        when(doctorRepository.findById(7L)).thenReturn(Optional.of(demotedDoc));
        when(doctorRepository.findById(99L)).thenReturn(Optional.empty());

        // Active doctor -> authenticated
        runFilter(filter, tokenService.issueToken("5", "DOCTOR"));
        assertNotNull(SecurityContextHolder.getContext().getAuthentication());
        assertEquals("5", SecurityContextHolder.getContext().getAuthentication().getName());

        // Deactivated doctor -> rejected
        runFilter(filter, tokenService.issueToken("6", "DOCTOR"));
        assertNull(SecurityContextHolder.getContext().getAuthentication());

        // Deleted doctor -> rejected
        runFilter(filter, tokenService.issueToken("99", "DOCTOR"));
        assertNull(SecurityContextHolder.getContext().getAuthentication());

        // Demoted admin doctor -> rejected
        runFilter(filter, tokenService.issueToken("7", "ADMIN"));
        assertNull(SecurityContextHolder.getContext().getAuthentication());

        // Legacy admin_settings login with valid credential stamp -> accepted
        AdminSettings adminRow = AdminSettings.builder()
                .id(1L).username("clinic").password("$2a$10$SyntheticAdminBcryptHash").build();
        when(adminSettingsService.getAdminSettings()).thenReturn(adminRow);
        String stampedAdmin = tokenService.buildAdminSubject("clinic", "$2a$10$SyntheticAdminBcryptHash");
        runFilter(filter, tokenService.issueToken(stampedAdmin, "ADMIN"));
        assertNotNull(SecurityContextHolder.getContext().getAuthentication());
    }

    private void runFilter(BearerTokenAuthFilter filter, String token) throws Exception {
        SecurityContextHolder.clearContext();
        MockHttpServletRequest req = new MockHttpServletRequest();
        req.addHeader("Authorization", "Bearer " + token);
        filter.doFilter(req, new MockHttpServletResponse(), new MockFilterChain());
    }

    @Test
    void authTokenService_validatesV2ClaimsExpiryRotationAndShortSecret() throws Exception {
        AuthTokenService svc = new AuthTokenService(AUTH_SECRET_CURRENT, AUTH_SECRET_PREV);
        String issued = svc.issueToken("5", "DOCTOR");
        var verified = svc.verifyToken(issued);
        assertTrue(verified.isPresent());
        assertEquals(AuthTokenService.EXPECTED_ISSUER, verified.get().issuer());
        assertEquals(AuthTokenService.EXPECTED_AUDIENCE, verified.get().audience());
        assertNotNull(verified.get().jti());

        long future = Instant.now().getEpochSecond() + 3600;
        // Wrong issuer / audience / blank jti / legacy v1 -> all rejected
        assertTrue(svc.verifyToken(signCustomToken(AUTH_SECRET_CURRENT,
                "v2|wrong-iss|karna-clinic-portal|jti-1|5|DOCTOR|" + future)).isEmpty());
        assertTrue(svc.verifyToken(signCustomToken(AUTH_SECRET_CURRENT,
                "v2|karna-clinic-api|wrong-aud|jti-1|5|DOCTOR|" + future)).isEmpty());
        assertTrue(svc.verifyToken(signCustomToken(AUTH_SECRET_CURRENT,
                "v2|karna-clinic-api|karna-clinic-portal| |5|DOCTOR|" + future)).isEmpty());
        assertTrue(svc.verifyToken(signCustomToken(AUTH_SECRET_CURRENT,
                "v1|5|DOCTOR|" + future)).isEmpty());

        // Previous secret accepted during zero-downtime rotation
        String prevIssued = signCustomToken(AUTH_SECRET_PREV,
                "v2|karna-clinic-api|karna-clinic-portal|jti-prev|5|DOCTOR|" + future);
        assertTrue(svc.verifyToken(prevIssued).isPresent());

        // Short secret fails closed
        AuthTokenService shortSecret = new AuthTokenService("too-short");
        assertThrows(IllegalStateException.class, () -> shortSecret.issueToken("5", "DOCTOR"));
        assertTrue(shortSecret.verifyToken(issued).isEmpty());
    }

    // =========================================================================
    // P25-MED-04: Secret Separation, Legacy Capability Support & Startup Guard
    // =========================================================================

    @Test
    void capabilitySecrets_separateDomainsPreserveLegacyAndValidateStartup() {
        MeetingAccessService legacyMeet = new MeetingAccessService(LEGACY_SECRET);
        String oldMeetToken = legacyMeet.generateToken("KC-OLD1", "PATIENT");
        MeetingAccessService rotatedMeet = new MeetingAccessService(MEET_SECRET, "", LEGACY_SECRET);
        assertTrue(rotatedMeet.verifyToken(oldMeetToken, "KC-OLD1"));
        assertFalse(new MeetingAccessService(RX_SECRET).verifyToken(oldMeetToken, "KC-OLD1"));

        PrescriptionAccessService legacyRx = new PrescriptionAccessService(LEGACY_SECRET, legacyMeet);
        String oldRxToken = legacyRx.generatePatientPrescriptionToken("42");
        PrescriptionAccessService rotatedRx = new PrescriptionAccessService(RX_SECRET, "", LEGACY_SECRET, rotatedMeet);
        assertTrue(rotatedRx.verifyPatientPrescriptionToken(oldRxToken, "42"));
        assertFalse(new PrescriptionAccessService(MEET_SECRET, rotatedMeet).verifyPatientPrescriptionToken(oldRxToken, "42"));

        // Startup validator passes in strict mode when all secrets are strong & distinct
        MockEnvironment prodEnv = new MockEnvironment();
        prodEnv.setActiveProfiles("prod");
        TokenSecretsValidator valid = new TokenSecretsValidator(
                prodEnv, false, AUTH_SECRET_CURRENT, OAUTH_SECRET, MEET_SECRET, RX_SECRET, WA_APP_SECRET);
        valid.afterPropertiesSet();

        // Fails startup in prod when missing or reused identically across domains
        TokenSecretsValidator missing = new TokenSecretsValidator(
                prodEnv, false, AUTH_SECRET_CURRENT, OAUTH_SECRET, MEET_SECRET, RX_SECRET, "");
        assertThrows(IllegalStateException.class, missing::afterPropertiesSet);

        TokenSecretsValidator reused = new TokenSecretsValidator(
                prodEnv, false, AUTH_SECRET_CURRENT, AUTH_SECRET_CURRENT, MEET_SECRET, RX_SECRET, WA_APP_SECRET);
        assertThrows(IllegalStateException.class, reused::afterPropertiesSet);
    }
}
