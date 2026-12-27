package com.karnaclinic.security;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.lang.reflect.Field;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.BeanCreationException;
import org.springframework.boot.LazyInitializationBeanFactoryPostProcessor;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Lazy;
import org.springframework.core.env.MapPropertySource;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.config.ScheduledTaskHolder;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.web.client.RestTemplate;
import org.springframework.web.cors.CorsConfiguration;
import org.springframework.web.cors.CorsConfigurationSource;
import org.springframework.web.cors.DefaultCorsProcessor;

import com.karnaclinic.config.SecurityConfig;
import com.karnaclinic.config.TokenSecretsValidator;
import com.karnaclinic.config.WebConfig;
import com.karnaclinic.entity.Appointment;
import com.karnaclinic.repository.AppointmentRepository;
import com.karnaclinic.service.AdminConsultationService;
import com.karnaclinic.service.AppointmentReminderService;
import com.karnaclinic.service.EmailService;
import com.karnaclinic.service.MeetingAccessService;
import com.karnaclinic.service.MeetingRetryScheduler;
import com.karnaclinic.service.MeetingService;
import com.karnaclinic.service.WhatsAppService;

/**
 * Phase 2.7.4 staging-blocker regression tests verifying CORS externalization,
 * strict {@code staging} startup validation, deterministic {@code @Scheduled}
 * bean registration under lazy initialization, WhatsApp timeouts/isolation,
 * {@code exec java} Docker entrypoint, and {@code Asia/Kolkata} date handling.
 *
 * <p><b>Scope note:</b> Isolated unit/mocked Spring context tests; they do not
 * claim live staging scheduler execution or real external API connectivity.</p>
 */
class Phase274StagingBlockerTests {

    private Map<String, Object> validStagingProps() {
        Map<String, Object> props = new LinkedHashMap<>();
        props.put("spring.main.lazy-initialization", "true");
        props.put("token.secrets.strict-validation", "false"); // staging profile alone must enforce strict!
        props.put("AUTH_TOKEN_SECRET", "auth-secret-phase-274-32-bytes-minimum-1!");
        props.put("GOOGLE_OAUTH_STATE_SECRET", "oauth-secret-phase-274-32-bytes-minimum-2");
        props.put("MEETING_TOKEN_SECRET", "meet-secret-phase-274-32-bytes-minimum-3!");
        props.put("PRESCRIPTION_TOKEN_SECRET", "rx-secret-phase-274-32-bytes-minimum-444!");
        props.put("REPORT_TOKEN_SECRET", "report-secret-phase-274-32-bytes-min-55!");
        props.put("WHATSAPP_APP_SECRET", "wa-app-secret-phase-274-distinct-666");
        props.put("whatsapp.webhook.verify.token", "wa-verify-token-phase-274-distinct-7");
        props.put("razorpay.webhook.secret", "rzp-webhook-secret-phase-274-distinct");
        props.put("GOOGLE_TOKEN_ENCRYPTION_KEY", Base64.getEncoder().encodeToString(new byte[32]));
        props.put("GOOGLE_CLIENT_ID", "staging-client.apps.googleusercontent.com");
        props.put("GOOGLE_CLIENT_SECRET", "synthetic-google-oauth-secret-274");
        props.put("GOOGLE_REDIRECT_URI", "https://staging-api.example.test/oauth2/callback/google");
        props.put("SUPABASE_URL", "https://staging-project.supabase.co");
        props.put("SUPABASE_SERVICE_ROLE_KEY", "synthetic-supabase-service-role-274");
        return props;
    }

    private AnnotationConfigApplicationContext bootLazyValidatorContext(
            String[] profiles,
            Map<String, Object> props) {
        AnnotationConfigApplicationContext ctx = new AnnotationConfigApplicationContext();
        MockEnvironment env = new MockEnvironment();
        env.setActiveProfiles(profiles);
        env.getPropertySources().addFirst(new MapPropertySource("stagingProps", props));
        ctx.setEnvironment(env);
        ctx.addBeanFactoryPostProcessor(new LazyInitializationBeanFactoryPostProcessor());
        ctx.register(TokenSecretsValidator.class);
        ctx.refresh();
        return ctx;
    }

    // =========================================================================
    // 1. CORS Externalization (Allowed, Rejected, Preflight, Wildcard Blocked)
    // =========================================================================

    @Test
    void corsAllowsDefaultAndExplicitStagingOrigins_rejectsUnknownAndWildcards() throws Exception {
        // Default preserves all 4 production origins and exposed headers
        CorsConfigurationSource defaultSource =
                SecurityConfig.buildCorsConfigurationSource(SecurityConfig.DEFAULT_CORS_ALLOWED_ORIGINS);
        CorsConfiguration defaultCfg = defaultSource.getCorsConfiguration(new MockHttpServletRequest("GET", "/api/health"));
        assertNotNull(defaultCfg);
        assertTrue(defaultCfg.getAllowedOrigins().containsAll(List.of(
                "http://localhost:5173",
                "https://karna-clinic-frontend.vercel.app",
                "https://karnaclinic.com",
                "https://www.karnaclinic.com")));
        assertTrue(Boolean.TRUE.equals(defaultCfg.getAllowCredentials()));
        assertEquals(List.of("Authorization", "X-Report-Token"), defaultCfg.getExposedHeaders());

        // Externalized staging origins (with extra whitespace)
        CorsConfigurationSource stagingSource = SecurityConfig.buildCorsConfigurationSource(
                " https://staging.karnaclinic.com , https://karna-preview.vercel.app ");
        CorsConfiguration stagingCfg = stagingSource.getCorsConfiguration(
                new MockHttpServletRequest("POST", "/api/appointments/1/reports"));
        DefaultCorsProcessor processor = new DefaultCorsProcessor();

        // Allowed origin
        MockHttpServletRequest allowedReq = new MockHttpServletRequest("POST", "/api/appointments/1/reports");
        allowedReq.addHeader("Origin", "https://staging.karnaclinic.com");
        MockHttpServletResponse allowedRes = new MockHttpServletResponse();
        assertTrue(processor.processRequest(stagingCfg, allowedReq, allowedRes));
        assertEquals("https://staging.karnaclinic.com", allowedRes.getHeader("Access-Control-Allow-Origin"));
        assertEquals("Authorization, X-Report-Token", allowedRes.getHeader("Access-Control-Expose-Headers"));

        // Preflight OPTIONS for allowed staging origin
        MockHttpServletRequest preflightReq = new MockHttpServletRequest("OPTIONS", "/api/appointments/1/reports");
        preflightReq.addHeader("Origin", "https://karna-preview.vercel.app");
        preflightReq.addHeader("Access-Control-Request-Method", "POST");
        preflightReq.addHeader("Access-Control-Request-Headers", "X-Report-Token");
        MockHttpServletResponse preflightRes = new MockHttpServletResponse();
        assertTrue(processor.processRequest(stagingCfg, preflightReq, preflightRes));
        assertEquals("https://karna-preview.vercel.app", preflightRes.getHeader("Access-Control-Allow-Origin"));
        assertEquals("true", preflightRes.getHeader("Access-Control-Allow-Credentials"));

        // Rejected origin
        MockHttpServletRequest deniedReq = new MockHttpServletRequest("POST", "/api/appointments/1/reports");
        deniedReq.addHeader("Origin", "https://evil.example.test");
        MockHttpServletResponse deniedRes = new MockHttpServletResponse();
        assertFalse(processor.processRequest(stagingCfg, deniedReq, deniedRes));
        assertNull(deniedRes.getHeader("Access-Control-Allow-Origin"));

        // Wildcard, subdomain wildcard, blank, and schemeless origins fail closed
        assertThrows(IllegalStateException.class, () -> SecurityConfig.buildCorsConfigurationSource("*"));
        assertThrows(IllegalStateException.class, () -> SecurityConfig.buildCorsConfigurationSource("https://*.karnaclinic.com"));
        assertThrows(IllegalStateException.class, () -> SecurityConfig.buildCorsConfigurationSource("   "));
        assertThrows(IllegalStateException.class, () -> SecurityConfig.buildCorsConfigurationSource("staging.karnaclinic.com"));
    }

    // =========================================================================
    // 2. Staging Profile Strict Validation + Google OAuth / Supabase Checks
    // =========================================================================

    @Test
    void stagingProfileEnforcesStrictSecretGoogleAndSupabaseValidation() {
        // Valid staging config boots eagerly under lazy initialization
        try (AnnotationConfigApplicationContext ok =
                bootLazyValidatorContext(new String[]{"staging"}, validStagingProps())) {
            assertTrue(ok.getDefaultListableBeanFactory().containsSingleton("tokenSecretsValidator"));
        }

        // Missing or invalid Google OAuth & Supabase vars fail cleanly without leaking values
        List<String[]> badCases = List.of(
                new String[]{"GOOGLE_CLIENT_ID", ""},
                new String[]{"GOOGLE_CLIENT_ID", "CLIENT_ID"},
                new String[]{"GOOGLE_CLIENT_SECRET", ""},
                new String[]{"GOOGLE_CLIENT_SECRET", "CLIENT_SECRET"},
                new String[]{"GOOGLE_REDIRECT_URI", ""},
                new String[]{"GOOGLE_REDIRECT_URI", "http://localhost:8080/oauth2/callback/google"},
                new String[]{"GOOGLE_REDIRECT_URI", "http://staging.example.test/oauth2/callback/google"},
                new String[]{"SUPABASE_URL", ""},
                new String[]{"SUPABASE_URL", "http://insecure.supabase.co"},
                new String[]{"SUPABASE_SERVICE_ROLE_KEY", ""}
        );

        for (String[] bad : badCases) {
            Map<String, Object> props = validStagingProps();
            props.put(bad[0], bad[1]);
            BeanCreationException ex = assertThrows(
                    BeanCreationException.class,
                    () -> bootLazyValidatorContext(new String[]{"staging"}, props),
                    "Expected failure for " + bad[0] + "=" + bad[1]);
            assertTrue(ex.getMostSpecificCause() instanceof IllegalStateException);
            assertTrue(ex.getMostSpecificCause().getMessage().contains(bad[0]));
            assertFalse(ex.getMostSpecificCause().getMessage().contains("synthetic-supabase-service-role-274"));
            assertFalse(ex.getMostSpecificCause().getMessage().contains("synthetic-google-oauth-secret-274"));
        }

        // Local dev (no staging/prod profile, strict=false) remains usable with warnings only
        Map<String, Object> dev = validStagingProps();
        dev.remove("GOOGLE_CLIENT_ID");
        dev.remove("SUPABASE_SERVICE_ROLE_KEY");
        try (AnnotationConfigApplicationContext devCtx = bootLazyValidatorContext(new String[]{}, dev)) {
            assertTrue(devCtx.getDefaultListableBeanFactory().containsSingleton("tokenSecretsValidator"));
        }
    }

    // =========================================================================
    // 3. Deterministic Scheduler Registration Under Lazy Initialization
    // =========================================================================

    @Configuration
    @EnableScheduling
    static class LazySchedulerTestConfig {
        @Bean
        AppointmentRepository appointmentRepository() {
            return mock(AppointmentRepository.class);
        }

        @Bean
        MeetingService meetingService() {
            return mock(MeetingService.class);
        }

        @Bean
        EmailService emailService() {
            return mock(EmailService.class);
        }

        @Bean
        WhatsAppService whatsAppService() {
            return mock(WhatsAppService.class);
        }

        @Bean
        MeetingAccessService meetingAccessService() {
            return mock(MeetingAccessService.class);
        }
    }

    @Test
    void schedulersCarryLazyFalseAndRegisterUnderLazyInitialization() {
        Lazy retryLazy = MeetingRetryScheduler.class.getAnnotation(Lazy.class);
        Lazy reminderLazy = AppointmentReminderService.class.getAnnotation(Lazy.class);
        assertNotNull(retryLazy);
        assertFalse(retryLazy.value());
        assertNotNull(reminderLazy);
        assertFalse(reminderLazy.value());

        try (AnnotationConfigApplicationContext ctx = new AnnotationConfigApplicationContext()) {
            ctx.addBeanFactoryPostProcessor(new LazyInitializationBeanFactoryPostProcessor());
            ctx.register(
                    LazySchedulerTestConfig.class,
                    MeetingRetryScheduler.class,
                    AppointmentReminderService.class);
            ctx.refresh();

            assertTrue(ctx.getDefaultListableBeanFactory().containsSingleton("meetingRetryScheduler"));
            assertTrue(ctx.getDefaultListableBeanFactory().containsSingleton("appointmentReminderService"));

            ScheduledTaskHolder holder = ctx.getBean(ScheduledTaskHolder.class);
            assertTrue(holder.getScheduledTasks().size() >= 2,
                    "Both @Scheduled tasks must be registered eagerly despite lazy init.");
        }
    }

    // =========================================================================
    // 4. WhatsApp Timeouts, Admin Isolation, Dockerfile exec, Asia/Kolkata
    // =========================================================================

    @Test
    void webConfigRestTemplateHasExplicitTimeouts_andBlankAdminNumbersSendNothing() throws Exception {
        WebConfig webConfig = new WebConfig();
        RestTemplate rt = webConfig.restTemplate();
        assertTrue(rt.getRequestFactory() instanceof SimpleClientHttpRequestFactory);
        SimpleClientHttpRequestFactory factory = (SimpleClientHttpRequestFactory) rt.getRequestFactory();

        Field connectField = SimpleClientHttpRequestFactory.class.getDeclaredField("connectTimeout");
        connectField.setAccessible(true);
        Field readField = SimpleClientHttpRequestFactory.class.getDeclaredField("readTimeout");
        readField.setAccessible(true);
        assertEquals(WebConfig.HTTP_CONNECT_TIMEOUT_MS, connectField.getInt(factory));
        assertEquals(WebConfig.HTTP_READ_TIMEOUT_MS, readField.getInt(factory));

        // Blank staging admin WhatsApp numbers must never trigger outbound admin calls
        RestTemplate mockRt = mock(RestTemplate.class);
        WhatsAppService wa = new WhatsAppService(mockRt, new MeetingAccessService("meet-secret-274-32-bytes-minimum-xx!"));
        ReflectionTestUtils.setField(wa, "adminNumber1", "");
        ReflectionTestUtils.setField(wa, "adminNumber2", "   ");
        ReflectionTestUtils.setField(wa, "whatsappApiUrl", "https://graph.facebook.com/v25.0");
        ReflectionTestUtils.setField(wa, "phoneNumberId", "test-phone-id");
        ReflectionTestUtils.setField(wa, "accessToken", "synthetic-wa-token");
        ReflectionTestUtils.setField(wa, "adminAppointmentTemplateName", "admin_appointment");
        ReflectionTestUtils.setField(wa, "frontendPublicUrl", "https://staging.example.test");

        Appointment appt = Appointment.builder()
                .appointmentId("KC-WA274")
                .fullName("Test Patient")
                .appointmentDate(LocalDate.of(2026, 12, 26))
                .slot("10:00 AM")
                .build();
        wa.sendAdminAppointmentAlert(appt);
        wa.sendAdminAppointmentReminder(appt);
        verifyNoInteractions(mockRt);
    }

    @Test
    void adminConsultationTodayUsesAsiaKolkata_andDockerfileUsesExecJava() throws Exception {
        AppointmentRepository repo = mock(AppointmentRepository.class);
        LocalDate istToday = LocalDate.now(ZoneId.of("Asia/Kolkata"));
        when(repo.findByAppointmentDateAndStatus(istToday, "BOOKED")).thenReturn(List.of());

        AdminConsultationService svc = new AdminConsultationService(repo);
        assertTrue(svc.getTodayConsultations().isEmpty());
        verify(repo).findByAppointmentDateAndStatus(istToday, "BOOKED");

        String dockerfile = Files.readString(Path.of("Dockerfile"));
        assertTrue(dockerfile.contains("exec java "), "Dockerfile ENTRYPOINT must use 'exec java' for SIGTERM.");
    }
}
