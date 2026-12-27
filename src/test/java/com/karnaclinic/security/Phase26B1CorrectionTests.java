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
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.util.Base64;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.locks.ReentrantLock;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.http.MediaType;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.SimpleTransactionStatus;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.karnaclinic.config.TokenSecretsValidator;
import com.karnaclinic.controller.PaymentController;
import com.karnaclinic.controller.WhatsAppWebhookController;
import com.karnaclinic.entity.AdminSettings;
import com.karnaclinic.entity.Appointment;
import com.karnaclinic.repository.AppointmentRepository;
import com.karnaclinic.repository.DoctorRepository;
import com.karnaclinic.service.AdminSettingsService;
import com.karnaclinic.service.AppointmentService;
import com.karnaclinic.service.EmailService;
import com.karnaclinic.service.MeetingAccessService;
import com.karnaclinic.service.MeetingService;
import com.karnaclinic.service.PrescriptionAccessService;
import com.karnaclinic.service.RazorpayService;
import com.karnaclinic.service.WhatsAppService;

/**
 * Phase 2.6B.1 regression tests closing review findings:
 * <ul>
 *   <li>P26BR-HIGH-01: Full production secret validation (all 8 keys + optional grace keys).</li>
 *   <li>P26BR-HIGH-02: Cancel-vs-capture race under {@code PESSIMISTIC_WRITE} &amp; malformed JSON 400.</li>
 *   <li>P26BR-MED-01: Legacy admin password-change token revocation &amp; capability key hardening.</li>
 *   <li>P26BR-MED-02 &amp; P26BR-LOW-01: MockMvc raw-byte webhook signatures, {@code text/plain}, 413 cap.</li>
 * </ul>
 */
@ExtendWith(MockitoExtension.class)
class Phase26B1CorrectionTests {

    private static final String AUTH_KEY = "auth-key-phase-26b1-32-bytes-minimum-01";
    private static final String OAUTH_KEY = "oauth-key-phase-26b1-32-bytes-minimum-02";
    private static final String MEET_KEY = "meet-key-phase-26b1-32-bytes-minimum-03";
    private static final String RX_KEY = "rx-key-phase-26b1-32-bytes-minimum-004";
    private static final String LEGACY_KEY = "legacy-key-phase-26b1-32-bytes-min-005";
    private static final String WA_APP_SECRET = "wa-app-secret-distinct-hex-0123456789";
    private static final String WA_VERIFY_TOKEN = "wa-verify-token-separate-value";
    private static final String RZP_SECRET = "rzp-webhook-secret-distinct-0123456789";
    private static final String AES_KEY_B64 = Base64.getEncoder().encodeToString(new byte[32]);

    @Mock
    private AppointmentRepository appointmentRepository;
    @Mock
    private DoctorRepository doctorRepository;
    @Mock
    private AdminSettingsService adminSettingsService;
    @Mock
    private EmailService emailService;
    @Mock
    private WhatsAppService whatsAppService;
    @Mock
    private MeetingService meetingService;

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

    private PlatformTransactionManager lockedTxManager() {
        ReentrantLock lock = new ReentrantLock();
        PlatformTransactionManager tx = mock(PlatformTransactionManager.class);
        lenient().when(tx.getTransaction(any())).thenAnswer(inv -> {
            lock.lock();
            return new SimpleTransactionStatus();
        });
        lenient().doAnswer(inv -> {
            if (lock.isHeldByCurrentThread()) {
                lock.unlock();
            }
            return null;
        }).when(tx).commit(any());
        lenient().doAnswer(inv -> {
            if (lock.isHeldByCurrentThread()) {
                lock.unlock();
            }
            return null;
        }).when(tx).rollback(any());
        return tx;
    }

    // =========================================================================
    // P26BR-HIGH-01: Full Production Secret Validation
    // =========================================================================

    @Test
    void tokenSecretsValidator_enforcesAll8KeysEncryptionFormatDistinctnessAndOptionalKeys() {
        MockEnvironment prod = new MockEnvironment();
        prod.setActiveProfiles("prod");

        // All valid and distinct -> passes
        new TokenSecretsValidator(
                prod, false, AUTH_KEY, OAUTH_KEY, MEET_KEY, RX_KEY,
                WA_APP_SECRET, WA_VERIFY_TOKEN, RZP_SECRET, AES_KEY_B64,
                LEGACY_KEY, "", "", "").afterPropertiesSet();

        // Bad Base64 AES key -> fails without leaking value
        TokenSecretsValidator badAes = new TokenSecretsValidator(
                prod, false, AUTH_KEY, OAUTH_KEY, MEET_KEY, RX_KEY,
                WA_APP_SECRET, WA_VERIFY_TOKEN, RZP_SECRET, "not-valid-32-bytes",
                "", "", "", "");
        IllegalStateException aesEx = assertThrows(IllegalStateException.class, badAes::afterPropertiesSet);
        assertFalse(aesEx.getMessage().contains("not-valid-32-bytes"));

        // WHATSAPP_APP_SECRET equal to verify token -> fails
        TokenSecretsValidator reusedWa = new TokenSecretsValidator(
                prod, false, AUTH_KEY, OAUTH_KEY, MEET_KEY, RX_KEY,
                WA_VERIFY_TOKEN, WA_VERIFY_TOKEN, RZP_SECRET, AES_KEY_B64,
                "", "", "", "");
        IllegalStateException waEx = assertThrows(IllegalStateException.class, reusedWa::afterPropertiesSet);
        assertFalse(waEx.getMessage().contains(WA_VERIFY_TOKEN));

        // Missing Razorpay webhook secret -> fails
        TokenSecretsValidator noRzp = new TokenSecretsValidator(
                prod, false, AUTH_KEY, OAUTH_KEY, MEET_KEY, RX_KEY,
                WA_APP_SECRET, WA_VERIFY_TOKEN, "", AES_KEY_B64,
                "", "", "", "");
        assertThrows(IllegalStateException.class, noRzp::afterPropertiesSet);

        // Short optional PREVIOUS/LEGACY key -> fails
        TokenSecretsValidator shortPrev = new TokenSecretsValidator(
                prod, false, AUTH_KEY, OAUTH_KEY, MEET_KEY, RX_KEY,
                WA_APP_SECRET, WA_VERIFY_TOKEN, RZP_SECRET, AES_KEY_B64,
                "too-short", "", "", "");
        assertThrows(IllegalStateException.class, shortPrev::afterPropertiesSet);
    }

    // =========================================================================
    // P26BR-HIGH-02: Cancel-vs-Capture Race Under PESSIMISTIC_WRITE
    // =========================================================================

    @Test
    void markPaymentSuccessful_neverRevivesConcurrentlyCancelledAppointment() throws Exception {
        PlatformTransactionManager tx = lockedTxManager();
        MeetingAccessService access = new MeetingAccessService(MEET_KEY);
        AppointmentService svc = new AppointmentService(
                appointmentRepository, emailService, whatsAppService,
                meetingService, access, doctorRepository, tx);

        Appointment appt = Appointment.builder()
                .id(50L)
                .appointmentId("KC-RACE-CAN")
                .doctorId(5L)
                .appointmentDate(LocalDate.of(2027, 3, 1))
                .slot("10:00 AM")
                .paymentAmount(500)
                .paymentStatus("PENDING_PAYMENT")
                .razorpayOrderId("ord_race_can")
                .status("PENDING_PAYMENT")
                .build();

        when(appointmentRepository.findByIdForUpdate(50L)).thenReturn(Optional.of(appt));
        when(appointmentRepository.findByRazorpayOrderIdForUpdate("ord_race_can")).thenReturn(Optional.of(appt));
        when(appointmentRepository.save(any())).thenAnswer(inv -> inv.getArgument(0));

        // Cancel first, then concurrent capture arrives
        svc.updateAppointmentStatus(50L, "CANCELLED");
        ExecutorService pool = Executors.newFixedThreadPool(2);
        CountDownLatch start = new CountDownLatch(1);
        Future<Appointment> f1 = pool.submit(() -> {
            start.await();
            return svc.markPaymentSuccessful("ord_race_can", "pay_late_1");
        });
        Future<Appointment> f2 = pool.submit(() -> {
            start.await();
            return svc.markPaymentSuccessful("ord_race_can", "pay_late_2");
        });
        start.countDown();
        f1.get();
        f2.get();
        pool.shutdown();

        assertEquals("CANCELLED", appt.getStatus());
        assertEquals("PENDING_PAYMENT", appt.getPaymentStatus());
        verify(meetingService, never()).enqueueMeetingCreation(any());
        verify(meetingService, never()).provisionMeetingForAppointment(any());
    }

    // =========================================================================
    // P26BR-MED-01: Legacy Admin Token Revocation & Capability Key Guards
    // =========================================================================

    @Test
    void adminToken_revokedImmediatelyWhenAdminPasswordChanges() throws Exception {
        AuthTokenService authTokens = new AuthTokenService(AUTH_KEY);
        BearerTokenAuthFilter filter = new BearerTokenAuthFilter(authTokens, doctorRepository, adminSettingsService);

        AdminSettings oldCreds = AdminSettings.builder()
                .id(1L).username("owner").password("$2a$10$OldHashValue1234567890").build();
        AdminSettings newCreds = AdminSettings.builder()
                .id(1L).username("owner").password("$2a$10$NewHashValue0987654321").build();

        String oldToken = authTokens.issueToken(
                authTokens.buildAdminSubject(oldCreds.getUsername(), oldCreds.getPassword()), "ADMIN");

        // Before password change -> accepted
        when(adminSettingsService.getAdminSettings()).thenReturn(oldCreds);
        runFilter(filter, oldToken);
        assertNotNull(SecurityContextHolder.getContext().getAuthentication());

        // After password change -> old token immediately rejected!
        when(adminSettingsService.getAdminSettings()).thenReturn(newCreds);
        runFilter(filter, oldToken);
        assertNull(SecurityContextHolder.getContext().getAuthentication());

        // Bare unstamped admin:owner token -> rejected!
        runFilter(filter, authTokens.issueToken("admin:owner", "ADMIN"));
        assertNull(SecurityContextHolder.getContext().getAuthentication());
    }

    @Test
    void capabilityServices_enforceMinKeyLengthAndLegacyCutoffFlag() {
        MeetingAccessService weakMeet = new MeetingAccessService("short-key");
        assertNull(weakMeet.generateToken("KC-1", "PATIENT"));
        assertFalse(weakMeet.verifyToken("a.b", "KC-1"));

        MeetingAccessService oldMeet = new MeetingAccessService(LEGACY_KEY);
        String oldMeetToken = oldMeet.generateToken("KC-1", "PATIENT");
        assertNotNull(oldMeetToken);
        MeetingAccessService disabledLegacyMeet = new MeetingAccessService(MEET_KEY, "", LEGACY_KEY, false);
        assertFalse(disabledLegacyMeet.verifyToken(oldMeetToken, "KC-1"));

        PrescriptionAccessService weakRx = new PrescriptionAccessService("short-key", weakMeet);
        assertNull(weakRx.generatePatientPrescriptionToken("1"));

        PrescriptionAccessService oldRx = new PrescriptionAccessService(LEGACY_KEY, oldMeet);
        String oldRxToken = oldRx.generatePatientPrescriptionToken("1");
        PrescriptionAccessService disabledLegacyRx = new PrescriptionAccessService(RX_KEY, "", LEGACY_KEY, false, oldMeet);
        assertFalse(disabledLegacyRx.verifyPatientPrescriptionToken(oldRxToken, "1"));
    }

    private void runFilter(BearerTokenAuthFilter filter, String token) throws Exception {
        SecurityContextHolder.clearContext();
        MockHttpServletRequest req = new MockHttpServletRequest();
        req.addHeader("Authorization", "Bearer " + token);
        filter.doFilter(req, new MockHttpServletResponse(), new MockFilterChain());
    }

    // =========================================================================
    // P26BR-MED-02 & P26BR-LOW-01: MockMvc Raw-Byte Webhook Tests
    // =========================================================================

    @Test
    void whatsappWebhook_mockMvcVerifiesRawBytesTextPlainAndPayloadCap() throws Exception {
        WhatsAppWebhookController controller = new WhatsAppWebhookController(
                WA_VERIFY_TOKEN, WA_APP_SECRET, new ObjectMapper());
        MockMvc mvc = MockMvcBuilders.standaloneSetup(controller).build();

        // GET handshake returns explicit text/plain
        mvc.perform(get("/api/whatsapp/webhook")
                        .param("hub.mode", "subscribe")
                        .param("hub.verify_token", WA_VERIFY_TOKEN)
                        .param("hub.challenge", "challenge-123"))
                .andExpect(status().isOk())
                .andExpect(content().contentTypeCompatibleWith(MediaType.TEXT_PLAIN))
                .andExpect(content().string("challenge-123"));

        // Raw JSON with unusual whitespace — verifies bytes aren't reserialized before HMAC!
        byte[] raw = "{  \"entry\" : [ ]  \n}".getBytes(StandardCharsets.UTF_8);
        String sig = "sha256=" + hmacHex(WA_APP_SECRET, raw);

        mvc.perform(post("/api/whatsapp/webhook")
                        .contentType(MediaType.APPLICATION_JSON)
                        .header("X-Hub-Signature-256", sig)
                        .content(raw))
                .andExpect(status().isOk())
                .andExpect(content().string("EVENT_RECEIVED"));

        mvc.perform(post("/api/whatsapp/webhook")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(raw))
                .andExpect(status().isUnauthorized());

        // Oversized (> 1 MB) rejected safely with 413
        byte[] oversized = new byte[1_048_577];
        mvc.perform(post("/api/whatsapp/webhook")
                        .contentType(MediaType.APPLICATION_JSON)
                        .header("X-Hub-Signature-256", "sha256=" + "0".repeat(64))
                        .content(oversized))
                .andExpect(status().isPayloadTooLarge());
    }

    @Test
    void razorpayWebhook_mockMvcVerifiesRawBytesMalformedJson400AndPayloadCap() throws Exception {
        RazorpayService rzp = new RazorpayService(
                appointmentRepository, mock(AppointmentService.class), lockedTxManager());
        ReflectionTestUtils.setField(rzp, "webhookSecret", RZP_SECRET);
        PaymentController controller = new PaymentController(rzp);
        MockMvc mvc = MockMvcBuilders.standaloneSetup(controller).build();

        // Valid signature, missing nested payload.payment.entity -> 400 (NOT 500!)
        byte[] malformedNested = "{  \"event\": \"payment.captured\",  \"payload\": { } }".getBytes(StandardCharsets.UTF_8);
        String sig = hmacHex(RZP_SECRET, malformedNested);

        mvc.perform(post("/api/payment/webhook")
                        .contentType(MediaType.APPLICATION_JSON)
                        .header("X-Razorpay-Signature", sig)
                        .content(malformedNested))
                .andExpect(status().isBadRequest());

        // Tampered raw byte -> 401
        byte[] tampered = "{ \"event\": \"payment.captured\", \"payload\": {} }".getBytes(StandardCharsets.UTF_8);
        mvc.perform(post("/api/payment/webhook")
                        .contentType(MediaType.APPLICATION_JSON)
                        .header("X-Razorpay-Signature", sig)
                        .content(tampered))
                .andExpect(status().isUnauthorized());

        // Oversized (> 1 MB) -> 413
        byte[] oversized = new byte[1_048_577];
        mvc.perform(post("/api/payment/webhook")
                        .contentType(MediaType.APPLICATION_JSON)
                        .header("X-Razorpay-Signature", "0".repeat(64))
                        .content(oversized))
                .andExpect(status().isPayloadTooLarge());
    }
}
