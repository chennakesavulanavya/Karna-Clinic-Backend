package com.karnaclinic.security;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.BeanCreationException;
import org.springframework.boot.LazyInitializationBeanFactoryPostProcessor;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.core.env.MapPropertySource;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.SimpleTransactionStatus;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.karnaclinic.config.TokenSecretsValidator;
import com.karnaclinic.controller.PaymentController;
import com.karnaclinic.controller.WhatsAppWebhookController;
import com.karnaclinic.repository.AppointmentRepository;
import com.karnaclinic.service.AppointmentService;
import com.karnaclinic.service.MeetingAccessService;
import com.karnaclinic.service.PrescriptionAccessService;
import com.karnaclinic.service.RazorpayService;

import jakarta.servlet.ReadListener;
import jakarta.servlet.ServletInputStream;

/**
 * Phase 2.6B.2 regression tests verifying:
 * <ul>
 *   <li>P26BR-HIGH-01: Eager {@code TokenSecretsValidator} startup under {@code spring.main.lazy-initialization=true}.</li>
 *   <li>P26BR-MED-02: {@link WebhookBodySizeLimitFilter} early rejection, bounded chunked reads, and raw-byte HMAC preservation.</li>
 *   <li>Strict token parsing: trailing dot/colon, empty/extra fields, expiry, signature, rotation, legacy cutoff.</li>
 * </ul>
 */
class Phase26B2CorrectionTests {

    private static final String AUTH_KEY = "auth-key-phase-26b2-32-bytes-minimum-01";
    private static final String AUTH_PREV = "auth-prev-phase-26b2-32-bytes-minimum-9";
    private static final String OAUTH_KEY = "oauth-key-phase-26b2-32-bytes-minimum-2";
    private static final String MEET_KEY = "meet-key-phase-26b2-32-bytes-minimum-03";
    private static final String MEET_PREV = "meet-prev-phase-26b2-32-bytes-minimum-8";
    private static final String RX_KEY = "rx-key-phase-26b2-32-bytes-minimum-0004";
    private static final String RX_PREV = "rx-prev-phase-26b2-32-bytes-minimum-07";
    private static final String REPORT_KEY = "report-key-phase-26b2-32-bytes-min-0006";
    private static final String LEGACY_KEY = "legacy-key-phase-26b2-32-bytes-min-0005";
    private static final String WA_APP_SECRET = "wa-app-secret-distinct-phase-26b2-1234";
    private static final String WA_VERIFY_TOKEN = "wa-verify-token-distinct-phase-26b2";
    private static final String RZP_SECRET = "rzp-webhook-secret-distinct-26b2-12345";
    private static final String AES_KEY_B64 = Base64.getEncoder().encodeToString(new byte[32]);

    private Map<String, Object> validProdProps() {
        Map<String, Object> props = new LinkedHashMap<>();
        props.put("spring.main.lazy-initialization", "true");
        props.put("token.secrets.strict-validation", "true");
        props.put("AUTH_TOKEN_SECRET", AUTH_KEY);
        props.put("GOOGLE_OAUTH_STATE_SECRET", OAUTH_KEY);
        props.put("MEETING_TOKEN_SECRET", MEET_KEY);
        props.put("PRESCRIPTION_TOKEN_SECRET", RX_KEY);
        props.put("REPORT_TOKEN_SECRET", REPORT_KEY);
        props.put("WHATSAPP_APP_SECRET", WA_APP_SECRET);
        props.put("whatsapp.webhook.verify.token", WA_VERIFY_TOKEN);
        props.put("razorpay.webhook.secret", RZP_SECRET);
        props.put("GOOGLE_TOKEN_ENCRYPTION_KEY", AES_KEY_B64);
        props.put("GOOGLE_CLIENT_ID", "synthetic-google-client-id.apps.googleusercontent.com");
        props.put("GOOGLE_CLIENT_SECRET", "synthetic-google-client-secret-value");
        props.put("GOOGLE_REDIRECT_URI", "https://staging.example.test/oauth2/callback/google");
        props.put("SUPABASE_URL", "https://staging-project.supabase.co");
        props.put("SUPABASE_SERVICE_ROLE_KEY", "synthetic-supabase-service-role-key");
        return props;
    }

    private AnnotationConfigApplicationContext bootLazyContext(
            String[] profiles,
            Map<String, Object> properties) {
        AnnotationConfigApplicationContext ctx = new AnnotationConfigApplicationContext();
        MockEnvironment env = new MockEnvironment();
        env.setActiveProfiles(profiles);
        env.getPropertySources().addFirst(new MapPropertySource("testProps", properties));
        ctx.setEnvironment(env);
        // Simulate Spring Boot's spring.main.lazy-initialization=true behavior explicitly.
        ctx.addBeanFactoryPostProcessor(new LazyInitializationBeanFactoryPostProcessor());
        ctx.register(TokenSecretsValidator.class);
        // Intentionally do NOT call ctx.getBean(TokenSecretsValidator.class) — refresh alone must run it!
        ctx.refresh();
        return ctx;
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

    // =========================================================================
    // Task 1: Eager Startup Secret Validation Under lazy-initialization=true
    // =========================================================================

    @Test
    void startupValidator_runsEagerlyWithLazyInitEnabledAndValidProdSecrets() {
        try (AnnotationConfigApplicationContext ctx = bootLazyContext(new String[]{"prod"}, validProdProps())) {
            assertTrue(ctx.getDefaultListableBeanFactory().containsSingleton("tokenSecretsValidator"));
        }
    }

    @Test
    void startupValidator_failsEagerlyWhenAnyRequiredSecretMissingInLazyProdContext() {
        List<String> required = List.of(
                "AUTH_TOKEN_SECRET",
                "GOOGLE_OAUTH_STATE_SECRET",
                "MEETING_TOKEN_SECRET",
                "PRESCRIPTION_TOKEN_SECRET",
                "REPORT_TOKEN_SECRET",
                "WHATSAPP_APP_SECRET",
                "whatsapp.webhook.verify.token",
                "razorpay.webhook.secret",
                "GOOGLE_TOKEN_ENCRYPTION_KEY");

        for (String missingKey : required) {
            Map<String, Object> props = validProdProps();
            props.remove(missingKey);
            BeanCreationException ex = assertThrows(
                    BeanCreationException.class,
                    () -> bootLazyContext(new String[]{"prod"}, props),
                    "Expected startup failure when missing " + missingKey);
            assertTrue(ex.getMostSpecificCause() instanceof IllegalStateException);
            assertTrue(ex.getMostSpecificCause().getMessage().contains(missingKey));
        }
    }

    @Test
    void startupValidator_rejectsWeakMalformedDuplicateVerifyTokenAndSamePreviousKeys() {
        // Weak token secret
        Map<String, Object> weak = validProdProps();
        weak.put("AUTH_TOKEN_SECRET", "too-short-secret");
        BeanCreationException weakEx = assertThrows(
                BeanCreationException.class,
                () -> bootLazyContext(new String[]{"prod"}, weak));
        assertFalse(weakEx.getMostSpecificCause().getMessage().contains("too-short-secret"));

        // Malformed Base64 AES key
        Map<String, Object> badB64 = validProdProps();
        badB64.put("GOOGLE_TOKEN_ENCRYPTION_KEY", "not!base64!key");
        assertThrows(BeanCreationException.class, () -> bootLazyContext(new String[]{"prod"}, badB64));

        // Wrong decoded length AES key (16 bytes instead of 32)
        Map<String, Object> shortAes = validProdProps();
        shortAes.put("GOOGLE_TOKEN_ENCRYPTION_KEY", Base64.getEncoder().encodeToString(new byte[16]));
        assertThrows(BeanCreationException.class, () -> bootLazyContext(new String[]{"prod"}, shortAes));

        // whatsapp.webhook.verify.token reused as razorpay.webhook.secret
        Map<String, Object> verifyDupRzp = validProdProps();
        verifyDupRzp.put("razorpay.webhook.secret", WA_VERIFY_TOKEN);
        BeanCreationException dupRzpEx = assertThrows(
                BeanCreationException.class,
                () -> bootLazyContext(new String[]{"prod"}, verifyDupRzp));
        assertFalse(dupRzpEx.getMostSpecificCause().getMessage().contains(WA_VERIFY_TOKEN));

        // whatsapp.webhook.verify.token reused as AUTH_TOKEN_SECRET
        Map<String, Object> verifyDupAuth = validProdProps();
        String longVerify = "verify-token-long-enough-to-be-32-bytes-000";
        verifyDupAuth.put("whatsapp.webhook.verify.token", longVerify);
        verifyDupAuth.put("AUTH_TOKEN_SECRET", longVerify);
        assertThrows(BeanCreationException.class, () -> bootLazyContext(new String[]{"prod"}, verifyDupAuth));

        // AUTH_TOKEN_SECRET_PREVIOUS equal to AUTH_TOKEN_SECRET
        Map<String, Object> samePrev = validProdProps();
        samePrev.put("AUTH_TOKEN_SECRET_PREVIOUS", AUTH_KEY);
        assertThrows(BeanCreationException.class, () -> bootLazyContext(new String[]{"prod"}, samePrev));

        // GOOGLE_TOKEN_ENCRYPTION_KEY reused as AUTH_TOKEN_SECRET
        Map<String, Object> aesDup = validProdProps();
        aesDup.put("AUTH_TOKEN_SECRET", AES_KEY_B64);
        assertThrows(BeanCreationException.class, () -> bootLazyContext(new String[]{"prod"}, aesDup));

        // Local dev (non-prod, strict=false) remains usable with warning only
        Map<String, Object> dev = validProdProps();
        dev.put("token.secrets.strict-validation", "false");
        dev.remove("MEETING_TOKEN_SECRET");
        try (AnnotationConfigApplicationContext ctx = bootLazyContext(new String[]{}, dev)) {
            assertTrue(ctx.getDefaultListableBeanFactory().containsSingleton("tokenSecretsValidator"));
        }
    }

    // =========================================================================
    // Task 2: WebhookBodySizeLimitFilter & Raw-Byte MockMvc Tests
    // =========================================================================

    @Test
    void webhookFilter_preservesValidRawBytesRejectsInvalid401Malformed400AndExactLimit() throws Exception {
        WebhookBodySizeLimitFilter filter = new WebhookBodySizeLimitFilter();

        // Razorpay webhook through filter
        RazorpayService rzp = new RazorpayService(
                mock(AppointmentRepository.class), mock(AppointmentService.class), mockTx());
        ReflectionTestUtils.setField(rzp, "webhookSecret", RZP_SECRET);
        MockMvc rzpMvc = MockMvcBuilders.standaloneSetup(new PaymentController(rzp))
                .addFilters(filter)
                .build();

        // Valid below limit with unusual whitespace -> HMAC matches exact raw bytes
        byte[] okRzp = "{  \"event\" : \"order.created\", \"payload\" : {} }".getBytes(StandardCharsets.UTF_8);
        rzpMvc.perform(post("/api/payment/webhook")
                        .contentType(MediaType.APPLICATION_JSON)
                        .header("X-Razorpay-Signature", hmacHex(RZP_SECRET, okRzp))
                        .content(okRzp))
                .andExpect(status().isOk())
                .andExpect(content().string("WEBHOOK_RECEIVED"));

        // Invalid signature through filter -> 401
        rzpMvc.perform(post("/api/payment/webhook")
                        .contentType(MediaType.APPLICATION_JSON)
                        .header("X-Razorpay-Signature", "0".repeat(64))
                        .content(okRzp))
                .andExpect(status().isUnauthorized());

        // Malformed JSON with valid signature through filter -> 400
        byte[] badJson = "{not-json".getBytes(StandardCharsets.UTF_8);
        rzpMvc.perform(post("/api/payment/webhook")
                        .contentType(MediaType.APPLICATION_JSON)
                        .header("X-Razorpay-Signature", hmacHex(RZP_SECRET, badJson))
                        .content(badJson))
                .andExpect(status().isBadRequest());

        // Exact 1 MB payload passes the size filter (fails signature with 401, NOT 413)
        byte[] exactLimit = new byte[WebhookBodySizeLimitFilter.MAX_WEBHOOK_BODY_BYTES];
        rzpMvc.perform(post("/api/payment/webhook")
                        .contentType(MediaType.APPLICATION_JSON)
                        .header("X-Razorpay-Signature", "0".repeat(64))
                        .content(exactLimit))
                .andExpect(status().isUnauthorized());

        // One byte over 1 MB -> 413
        byte[] overByOne = new byte[WebhookBodySizeLimitFilter.MAX_WEBHOOK_BODY_BYTES + 1];
        rzpMvc.perform(post("/api/payment/webhook")
                        .contentType(MediaType.APPLICATION_JSON)
                        .header("X-Razorpay-Signature", "0".repeat(64))
                        .content(overByOne))
                .andExpect(status().isPayloadTooLarge());

        // WhatsApp webhook through filter
        WhatsAppWebhookController wa = new WhatsAppWebhookController(
                WA_VERIFY_TOKEN, WA_APP_SECRET, new ObjectMapper());
        MockMvc waMvc = MockMvcBuilders.standaloneSetup(wa)
                .addFilters(filter)
                .build();

        byte[] okWa = "{  \"entry\": [ ]  \n}".getBytes(StandardCharsets.UTF_8);
        waMvc.perform(post("/api/whatsapp/webhook")
                        .contentType(MediaType.APPLICATION_JSON)
                        .header("X-Hub-Signature-256", "sha256=" + hmacHex(WA_APP_SECRET, okWa))
                        .content(okWa))
                .andExpect(status().isOk())
                .andExpect(content().string("EVENT_RECEIVED"));

        waMvc.perform(post("/api/whatsapp/webhook")
                        .contentType(MediaType.APPLICATION_JSON)
                        .header("X-Hub-Signature-256", "sha256=" + "0".repeat(64))
                        .content(overByOne))
                .andExpect(status().isPayloadTooLarge());
    }

    @Test
    void webhookFilter_rejectsOversizedContentLengthAndStopsReadingChunkedStream() throws Exception {
        WebhookBodySizeLimitFilter filter = new WebhookBodySizeLimitFilter();

        // 1) Oversized Content-Length header -> rejected BEFORE reading input stream
        AtomicLong headerBytesRead = new AtomicLong();
        HttpServletRequestWithCountingStream reqHeader = new HttpServletRequestWithCountingStream(
                "POST", "/api/payment/webhook", 5_000_000L, new byte[1024], headerBytesRead);
        MockHttpServletResponse resHeader = new MockHttpServletResponse();
        MockFilterChain chainHeader = new MockFilterChain();
        filter.doFilter(reqHeader, resHeader, chainHeader);
        assertEquals(HttpStatus.PAYLOAD_TOO_LARGE.value(), resHeader.getStatus());
        assertEquals(0L, headerBytesRead.get());

        // 2) Chunked request (Content-Length: -1) with 5 MB body -> stops reading right at 1 MB + 1
        AtomicLong chunkedBytesRead = new AtomicLong();
        byte[] fiveMb = new byte[5 * 1_048_576];
        HttpServletRequestWithCountingStream reqChunked = new HttpServletRequestWithCountingStream(
                "POST", "/api/whatsapp/webhook", -1L, fiveMb, chunkedBytesRead);
        MockHttpServletResponse resChunked = new MockHttpServletResponse();
        MockFilterChain chainChunked = new MockFilterChain();
        filter.doFilter(reqChunked, resChunked, chainChunked);
        assertEquals(HttpStatus.PAYLOAD_TOO_LARGE.value(), resChunked.getStatus());
        assertEquals(WebhookBodySizeLimitFilter.MAX_WEBHOOK_BODY_BYTES + 1L, chunkedBytesRead.get());

        // 3) Non-webhook path is skipped without touching body
        MockHttpServletRequest otherReq = new MockHttpServletRequest("POST", "/api/appointments");
        otherReq.setContent(new byte[10]);
        MockHttpServletResponse otherRes = new MockHttpServletResponse();
        MockFilterChain otherChain = new MockFilterChain();
        filter.doFilter(otherReq, otherRes, otherChain);
        assertEquals(HttpStatus.OK.value(), otherRes.getStatus());
        assertNotNull(otherChain.getRequest());
    }

    private static final class HttpServletRequestWithCountingStream extends MockHttpServletRequest {
        private final long declaredLength;
        private final byte[] streamBytes;
        private final AtomicLong counter;

        private HttpServletRequestWithCountingStream(
                String method, String uri, long declaredLength, byte[] streamBytes, AtomicLong counter) {
            super(method, uri);
            this.declaredLength = declaredLength;
            this.streamBytes = streamBytes;
            this.counter = counter;
        }

        @Override
        public long getContentLengthLong() {
            return declaredLength;
        }

        @Override
        public int getContentLength() {
            return declaredLength > Integer.MAX_VALUE ? -1 : (int) declaredLength;
        }

        @Override
        public ServletInputStream getInputStream() {
            ByteArrayInputStream bais = new ByteArrayInputStream(streamBytes);
            return new ServletInputStream() {
                @Override
                public boolean isFinished() {
                    return bais.available() == 0;
                }

                @Override
                public boolean isReady() {
                    return true;
                }

                @Override
                public void setReadListener(ReadListener readListener) {}

                @Override
                public int read() throws IOException {
                    int b = bais.read();
                    if (b != -1) {
                        counter.incrementAndGet();
                    }
                    return b;
                }

                @Override
                public int read(byte[] b, int off, int len) throws IOException {
                    int n = bais.read(b, off, len);
                    if (n > 0) {
                        counter.addAndGet(n);
                    }
                    return n;
                }
            };
        }
    }

    // =========================================================================
    // Task 4: Strict Token Parsing Across Auth, Meeting & Prescription Services
    // =========================================================================

    @Test
    void authTokenService_strictParsingAndPreviousKeyAdminRotation() throws Exception {
        AuthTokenService current = new AuthTokenService(AUTH_KEY, AUTH_PREV);
        AuthTokenService previous = new AuthTokenService(AUTH_PREV);
        long future = Instant.now().getEpochSecond() + 3600;
        long past = Instant.now().getEpochSecond() - 60;

        String valid = current.issueToken("5", "DOCTOR");
        assertTrue(current.verifyToken(valid).isPresent());
        // Trailing dot rejected strictly
        assertTrue(current.verifyToken(valid + ".").isEmpty());
        // Extra dot segment rejected
        assertTrue(current.verifyToken(valid + ".extra").isEmpty());
        // Invalid signature rejected
        assertTrue(current.verifyToken(valid.substring(0, valid.length() - 1) + "X").isEmpty());
        // Expired token rejected
        assertTrue(current.verifyToken(signCustomToken(
                AUTH_KEY, "v2|karna-clinic-api|karna-clinic-portal|jti-1|5|DOCTOR|" + past)).isEmpty());
        // Empty subject rejected
        assertTrue(current.verifyToken(signCustomToken(
                AUTH_KEY, "v2|karna-clinic-api|karna-clinic-portal|jti-1| |DOCTOR|" + future)).isEmpty());
        // Extra pipe component rejected
        assertTrue(current.verifyToken(signCustomToken(
                AUTH_KEY, "v2|karna-clinic-api|karna-clinic-portal|jti-1|5|DOCTOR|" + future + "|extra")).isEmpty());
        // Trailing pipe rejected
        assertTrue(current.verifyToken(signCustomToken(
                AUTH_KEY, "v2|karna-clinic-api|karna-clinic-portal|jti-1|5|DOCTOR|" + future + "|")).isEmpty());

        // Previous-key stamped admin token verifies during rotation; trailing colon rejected!
        String prevAdminSubj = previous.buildAdminSubject("owner", "$2a$10$HashA");
        String prevAdminToken = previous.issueToken(prevAdminSubj, "ADMIN");
        assertTrue(current.verifyToken(prevAdminToken).isPresent());
        assertTrue(current.verifyAdminSubjectStamp(prevAdminSubj, "owner", "$2a$10$HashA"));
        assertFalse(current.verifyAdminSubjectStamp(prevAdminSubj + ":", "owner", "$2a$10$HashA"));
        assertFalse(current.verifyAdminSubjectStamp("admin::" + prevAdminSubj.split(":")[2], "", "$2a$10$HashA"));
        assertFalse(current.verifyAdminSubjectStamp(prevAdminSubj, "owner", "$2a$10$HashB"));
    }

    @Test
    void capabilityServices_strictParsingPreviousKeyAndLegacyDisabled() throws Exception {
        long future = Instant.now().getEpochSecond() + 3600;
        long past = Instant.now().getEpochSecond() - 60;

        MeetingAccessService meetCurrent = new MeetingAccessService(MEET_KEY, MEET_PREV, LEGACY_KEY, true);
        MeetingAccessService meetDisabledLegacy = new MeetingAccessService(MEET_KEY, MEET_PREV, LEGACY_KEY, false);
        MeetingAccessService meetPrev = new MeetingAccessService(MEET_PREV);
        MeetingAccessService meetLegacy = new MeetingAccessService(LEGACY_KEY);

        String validMeet = meetCurrent.generateToken("KC-10", "PATIENT");
        assertTrue(meetCurrent.verifyToken(validMeet, "KC-10"));
        assertFalse(meetCurrent.verifyToken(validMeet + ".", "KC-10"));
        assertFalse(meetCurrent.verifyToken(validMeet.substring(0, validMeet.length() - 1) + "Z", "KC-10"));
        assertFalse(meetCurrent.verifyToken(signCustomToken(MEET_KEY, "KC-10|PATIENT|" + past), "KC-10"));
        assertFalse(meetCurrent.verifyToken(signCustomToken(MEET_KEY, " |PATIENT|" + future), " "));
        assertFalse(meetCurrent.verifyToken(signCustomToken(MEET_KEY, "KC-10| | " + future), "KC-10"));
        assertFalse(meetCurrent.verifyToken(signCustomToken(MEET_KEY, "KC-10|PATIENT|" + future + "|extra"), "KC-10"));
        assertFalse(meetCurrent.verifyToken(signCustomToken(MEET_KEY, "KC-10|PATIENT|" + future + "|"), "KC-10"));
        assertTrue(meetCurrent.verifyToken(meetPrev.generateToken("KC-10", "PATIENT"), "KC-10"));
        String oldMeet = meetLegacy.generateToken("KC-10", "PATIENT");
        assertTrue(meetCurrent.verifyToken(oldMeet, "KC-10"));
        assertFalse(meetDisabledLegacy.verifyToken(oldMeet, "KC-10"));

        PrescriptionAccessService rxCurrent = new PrescriptionAccessService(RX_KEY, RX_PREV, LEGACY_KEY, true, meetCurrent);
        PrescriptionAccessService rxDisabledLegacy = new PrescriptionAccessService(RX_KEY, RX_PREV, LEGACY_KEY, false, meetCurrent);
        PrescriptionAccessService rxPrev = new PrescriptionAccessService(RX_PREV, meetCurrent);
        PrescriptionAccessService rxLegacy = new PrescriptionAccessService(LEGACY_KEY, meetCurrent);

        String validRx = rxCurrent.generatePatientPrescriptionToken("42");
        assertTrue(rxCurrent.verifyPatientPrescriptionToken(validRx, "42"));
        assertFalse(rxCurrent.verifyPatientPrescriptionToken(validRx + ".", "42"));
        assertFalse(rxCurrent.verifyPatientPrescriptionToken(validRx.substring(0, validRx.length() - 1) + "Z", "42"));
        assertFalse(rxCurrent.verifyPatientPrescriptionToken(signCustomToken(RX_KEY, "RX|42|" + past), "42"));
        assertFalse(rxCurrent.verifyPatientPrescriptionToken(signCustomToken(RX_KEY, "RX| |" + future), " "));
        assertFalse(rxCurrent.verifyPatientPrescriptionToken(signCustomToken(RX_KEY, "RX|42|" + future + "|extra"), "42"));
        assertFalse(rxCurrent.verifyPatientPrescriptionToken(signCustomToken(RX_KEY, "RX|42|" + future + "|"), "42"));
        assertTrue(rxCurrent.verifyPatientPrescriptionToken(rxPrev.generatePatientPrescriptionToken("42"), "42"));
        String oldRx = rxLegacy.generatePatientPrescriptionToken("42");
        assertTrue(rxCurrent.verifyPatientPrescriptionToken(oldRx, "42"));
        assertFalse(rxDisabledLegacy.verifyPatientPrescriptionToken(oldRx, "42"));
    }
}
