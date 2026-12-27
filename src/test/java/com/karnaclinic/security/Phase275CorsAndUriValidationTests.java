package com.karnaclinic.security;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.options;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.lang.reflect.Method;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.BeanCreationException;
import org.springframework.boot.LazyInitializationBeanFactoryPostProcessor;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.core.env.MapPropertySource;
import org.springframework.http.MediaType;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.bind.annotation.CrossOrigin;
import org.springframework.web.cors.CorsConfigurationSource;
import org.springframework.web.filter.CorsFilter;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

import com.karnaclinic.config.CorsConfig;
import com.karnaclinic.config.SecurityConfig;
import com.karnaclinic.config.TokenSecretsValidator;
import com.karnaclinic.controller.DoctorAppointmentController;
import com.karnaclinic.controller.DoctorAuthController;
import com.karnaclinic.controller.PrescriptionController;
import com.karnaclinic.dto.DoctorLoginResponseDTO;
import com.karnaclinic.repository.AppointmentRepository;
import com.karnaclinic.service.AppointmentService;
import com.karnaclinic.service.DoctorAuthService;
import com.karnaclinic.service.MeetingAccessService;
import com.karnaclinic.service.PrescriptionAccessService;
import com.karnaclinic.service.PrescriptionPdfService;
import com.karnaclinic.service.PrescriptionService;
import com.karnaclinic.service.ReportAccessService;

/**
 * Phase 2.7.5 regression tests verifying:
 * <ul>
 *   <li>P274R-HIGH-01: Single CORS source of truth ({@link SecurityConfig}) with zero
 *       competing {@link CorsConfig} or controller {@code @CrossOrigin} rules, tested
 *       through Spring MVC {@link MockMvc} + {@link CorsFilter} across
 *       {@link DoctorAuthController}, {@link DoctorAppointmentController}, and
 *       {@link PrescriptionController}.</li>
 *   <li>P274R-MED-01: Strict {@code java.net.URI} validation on {@code CORS_ALLOWED_ORIGINS}.</li>
 *   <li>P274R-MED-02: Strict {@code java.net.URI} and loopback/unspecified host validation on
 *       {@code GOOGLE_REDIRECT_URI} and {@code SUPABASE_URL} under {@code staging}, {@code prod},
 *       and {@code production} profiles without false positives or secret leakage.</li>
 * </ul>
 *
 * <p><b>Scope note:</b> {@link MockMvc} tests exercise the real Spring {@link CorsFilter}
 * and Spring MVC request mapping/CORS processing using mocked service dependencies. Full
 * embedded Tomcat + PostgreSQL runtime testing remains pending staging deployment.</p>
 */
class Phase275CorsAndUriValidationTests {

    private static final String STAGING_ORIGIN = "https://staging.karnaclinic.com";
    private static final String EVIL_ORIGIN = "https://evil.example.test";

    // =========================================================================
    // P274R-HIGH-01: Single CORS Source of Truth & MockMvc Filter + MVC Tests
    // =========================================================================

    @Test
    void noCompetingCorsConfigOrControllerCrossOriginAnnotationsRemain() {
        assertNull(DoctorAuthController.class.getAnnotation(CrossOrigin.class));
        assertNull(DoctorAppointmentController.class.getAnnotation(CrossOrigin.class));
        assertNull(PrescriptionController.class.getAnnotation(CrossOrigin.class));

        for (Method method : CorsConfig.class.getDeclaredMethods()) {
            assertFalse(WebMvcConfigurer.class.isAssignableFrom(method.getReturnType()),
                    "CorsConfig must not register a competing WebMvcConfigurer CORS bean.");
        }
    }

    @Test
    void springMvcCorsFilterAllowsStagingAndRejectsEvilOriginAcrossAllThreeControllers() throws Exception {
        SecurityConfig securityConfig = new SecurityConfig(
                mock(BearerTokenAuthFilter.class),
                mock(AppointmentRepository.class),
                mock(MeetingAccessService.class),
                mock(ReportAccessService.class));
        ReflectionTestUtils.setField(securityConfig, "corsAllowedOrigins", STAGING_ORIGIN);
        CorsConfigurationSource corsSource = securityConfig.corsConfigurationSource();

        // Mocked controller collaborators (only testing CORS filter + MVC handler resolution)
        DoctorAuthService authService = mock(DoctorAuthService.class);
        when(authService.login(any())).thenReturn(mock(DoctorLoginResponseDTO.class));
        DoctorAuthController authCtrl = new DoctorAuthController(authService);

        MeetingAccessService meetAccess = mock(MeetingAccessService.class);
        when(meetAccess.canAccessDoctor(5L)).thenReturn(true);
        AppointmentService apptService = mock(AppointmentService.class);
        when(apptService.getDoctorTodayAppointments(5L)).thenReturn(0L);
        when(apptService.getDoctorCompletedAppointments(5L)).thenReturn(0L);
        when(apptService.getDoctorTotalAppointments(5L)).thenReturn(0L);
        when(apptService.getUpcomingAppointments(5L)).thenReturn(List.of());
        DoctorAppointmentController docApptCtrl = new DoctorAppointmentController(apptService, meetAccess);

        PrescriptionAccessService rxAccess = mock(PrescriptionAccessService.class);
        when(rxAccess.hasAuthenticatedUser()).thenReturn(true);
        when(rxAccess.canReadPrescription("KC-1", null, null)).thenReturn(true);
        PrescriptionService rxService = mock(PrescriptionService.class);
        when(rxService.findAppointmentForAuthorization("KC-1")).thenReturn(java.util.Optional.empty());
        when(rxService.searchPrescription("KC-1")).thenReturn(null);
        PrescriptionController rxCtrl = new PrescriptionController(
                rxService, mock(PrescriptionPdfService.class), rxAccess, meetAccess);

        MockMvc mvc = MockMvcBuilders
                .standaloneSetup(authCtrl, docApptCtrl, rxCtrl)
                .addFilters(new CorsFilter(corsSource))
                .build();

        // 1) DoctorAuthController: preflight, allowed POST, rejected POST
        mvc.perform(options("/api/doctor/login")
                        .header("Origin", STAGING_ORIGIN)
                        .header("Access-Control-Request-Method", "POST")
                        .header("Access-Control-Request-Headers", "Content-Type"))
                .andExpect(status().isOk())
                .andExpect(header().string("Access-Control-Allow-Origin", STAGING_ORIGIN))
                .andExpect(header().string("Access-Control-Allow-Credentials", "true"));

        mvc.perform(post("/api/doctor/login")
                        .header("Origin", STAGING_ORIGIN)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"email\":\"doc@example.test\",\"password\":\"pw\"}"))
                .andExpect(status().isOk())
                .andExpect(header().string("Access-Control-Allow-Origin", STAGING_ORIGIN))
                .andExpect(header().string("Access-Control-Allow-Credentials", "true"))
                .andExpect(header().string("Access-Control-Expose-Headers", "Authorization, X-Report-Token"));

        mvc.perform(post("/api/doctor/login")
                        .header("Origin", EVIL_ORIGIN)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"email\":\"doc@example.test\",\"password\":\"pw\"}"))
                .andExpect(status().isForbidden())
                .andExpect(header().doesNotExist("Access-Control-Allow-Origin"));

        // 2) DoctorAppointmentController: preflight, allowed GET, rejected GET
        mvc.perform(options("/api/doctor/dashboard/5")
                        .header("Origin", STAGING_ORIGIN)
                        .header("Access-Control-Request-Method", "GET")
                        .header("Access-Control-Request-Headers", "Authorization"))
                .andExpect(status().isOk())
                .andExpect(header().string("Access-Control-Allow-Origin", STAGING_ORIGIN));

        mvc.perform(get("/api/doctor/dashboard/5")
                        .header("Origin", STAGING_ORIGIN))
                .andExpect(status().isOk())
                .andExpect(header().string("Access-Control-Allow-Origin", STAGING_ORIGIN))
                .andExpect(header().string("Access-Control-Expose-Headers", "Authorization, X-Report-Token"));

        mvc.perform(get("/api/doctor/dashboard/5")
                        .header("Origin", EVIL_ORIGIN))
                .andExpect(status().isForbidden())
                .andExpect(header().doesNotExist("Access-Control-Allow-Origin"));

        // 3) PrescriptionController: preflight, allowed GET, rejected GET
        mvc.perform(options("/api/prescription/search/KC-1")
                        .header("Origin", STAGING_ORIGIN)
                        .header("Access-Control-Request-Method", "GET")
                        .header("Access-Control-Request-Headers", "X-Report-Token"))
                .andExpect(status().isOk())
                .andExpect(header().string("Access-Control-Allow-Origin", STAGING_ORIGIN));

        mvc.perform(get("/api/prescription/search/KC-1")
                        .header("Origin", STAGING_ORIGIN))
                .andExpect(status().isNotFound())
                .andExpect(header().string("Access-Control-Allow-Origin", STAGING_ORIGIN))
                .andExpect(header().string("Access-Control-Expose-Headers", "Authorization, X-Report-Token"));

        mvc.perform(get("/api/prescription/search/KC-1")
                        .header("Origin", EVIL_ORIGIN))
                .andExpect(status().isForbidden())
                .andExpect(header().doesNotExist("Access-Control-Allow-Origin"));
    }

    // =========================================================================
    // P274R-MED-01: Strict CORS Origin URI Validation
    // =========================================================================

    @Test
    void corsOriginValidationAcceptsProductionOriginsAndRejectsAllMalformedVariants() {
        // All 4 default production origins plus valid comma-separated origins and explicit port
        assertNotNull(SecurityConfig.buildCorsConfigurationSource(SecurityConfig.DEFAULT_CORS_ALLOWED_ORIGINS));
        assertNotNull(SecurityConfig.buildCorsConfigurationSource(
                "https://valid.example.com, https://other.example.com"));
        assertNotNull(SecurityConfig.buildCorsConfigurationSource(
                "https://staging.example.com, https://staging.example.com:8443"));

        List<String> invalid = List.of(
                "",
                "   ",
                ",",
                " , ",
                "https://valid.example.com,",
                ",https://valid.example.com",
                "https://valid.example.com,,https://other.example.com",
                "https://valid.example.com, ,https://other.example.com",
                "null",
                "*",
                "https://*.example.com",
                "https://",
                "http://",
                "https://staging.example.com/",
                "https://staging.example.com/app",
                "https://user:pass@staging.example.com",
                "https://staging.example.com:badport",
                "https://staging.example.com:",
                "https://staging.example.com:0",
                "https://staging.example.com:65536",
                "https://staging.example.com?a=1",
                "https://staging.example.com#frag",
                "https://bad host.example.com",
                "ftp://staging.example.com",
                "staging.example.com"
        );

        assertThrows(IllegalStateException.class, () -> SecurityConfig.buildCorsConfigurationSource(null));
        for (String bad : invalid) {
            assertThrows(
                    IllegalStateException.class,
                    () -> SecurityConfig.buildCorsConfigurationSource(bad),
                    "Expected rejection for CORS origin: " + bad);
        }
    }

    // =========================================================================
    // P274R-MED-02: Strict GOOGLE_REDIRECT_URI and SUPABASE_URL Validation
    // =========================================================================

    private Map<String, Object> baseValidProps() {
        Map<String, Object> props = new LinkedHashMap<>();
        props.put("spring.main.lazy-initialization", "true");
        props.put("token.secrets.strict-validation", "false");
        props.put("AUTH_TOKEN_SECRET", "auth-secret-phase-275-32-bytes-minimum-1!");
        props.put("GOOGLE_OAUTH_STATE_SECRET", "oauth-secret-phase-275-32-bytes-minimum-2");
        props.put("MEETING_TOKEN_SECRET", "meet-secret-phase-275-32-bytes-minimum-3!");
        props.put("PRESCRIPTION_TOKEN_SECRET", "rx-secret-phase-275-32-bytes-minimum-444!");
        props.put("REPORT_TOKEN_SECRET", "report-secret-phase-275-32-bytes-min-55!");
        props.put("WHATSAPP_APP_SECRET", "wa-app-secret-phase-275-distinct-666");
        props.put("whatsapp.webhook.verify.token", "wa-verify-token-phase-275-distinct-7");
        props.put("razorpay.webhook.secret", "rzp-webhook-secret-phase-275-distinct");
        props.put("GOOGLE_TOKEN_ENCRYPTION_KEY", Base64.getEncoder().encodeToString(new byte[32]));
        props.put("GOOGLE_CLIENT_ID", "staging-client.apps.googleusercontent.com");
        props.put("GOOGLE_CLIENT_SECRET", "synthetic-google-oauth-secret-275");
        props.put("GOOGLE_REDIRECT_URI", "https://staging-api.example.test/oauth2/callback/google");
        props.put("SUPABASE_URL", "https://staging-project.supabase.co");
        props.put("SUPABASE_SERVICE_ROLE_KEY", "synthetic-supabase-service-role-275");
        return props;
    }

    private AnnotationConfigApplicationContext bootValidator(String[] profiles, Map<String, Object> props) {
        AnnotationConfigApplicationContext ctx = new AnnotationConfigApplicationContext();
        MockEnvironment env = new MockEnvironment();
        env.setActiveProfiles(profiles);
        env.getPropertySources().addFirst(new MapPropertySource("testProps", props));
        ctx.setEnvironment(env);
        ctx.addBeanFactoryPostProcessor(new LazyInitializationBeanFactoryPostProcessor());
        ctx.register(TokenSecretsValidator.class);
        ctx.refresh();
        return ctx;
    }

    @Test
    void strictProfilesRejectLoopbackMalformedRedirectAndSupabaseUrls_withoutFalsePositivesOrLeaks() {
        // Valid public HTTPS hostnames (including hostname containing "localhost" substring) MUST pass!
        for (String validUrl : List.of(
                "https://staging-api.example.test/oauth2/callback/google",
                "https://not-localhost.example.com/oauth2/callback/google",
                "https://api.karnaclinic.com/oauth2/callback/google")) {
            Map<String, Object> okProps = baseValidProps();
            okProps.put("GOOGLE_REDIRECT_URI", validUrl);
            for (String profile : List.of("staging", "prod", "production")) {
                try (AnnotationConfigApplicationContext ctx = bootValidator(new String[]{profile}, okProps)) {
                    assertTrue(ctx.getDefaultListableBeanFactory().containsSingleton("tokenSecretsValidator"));
                }
            }
        }

        List<String> badRedirects = List.of(
                "https://",
                "http://staging.example.test/oauth2/callback/google",
                "https://user:pass@staging.example.test/oauth2/callback/google",
                "https://staging.example.test/oauth2/callback/google#frag",
                "https://localhost/oauth2/callback/google",
                "https://localhost./oauth2/callback/google",
                "https://sub.localhost/oauth2/callback/google",
                "https://127.0.0.1/oauth2/callback/google",
                "https://127.0.0.1./oauth2/callback/google",
                "https://127.0.0.2/oauth2/callback/google",
                "https://127.1/oauth2/callback/google",
                "https://0177.0.0.1/oauth2/callback/google",
                "https://2130706433/oauth2/callback/google",
                "https://0x7f000001/oauth2/callback/google",
                "https://0.0.0.0/oauth2/callback/google",
                "https://[::]/oauth2/callback/google",
                "https://[::1]/oauth2/callback/google",
                "https://[::ffff:127.0.0.1]/oauth2/callback/google",
                "https://[::ffff:7f00:1]/oauth2/callback/google",
                "https://[0:0:0:0:0:ffff:127.0.0.1]/oauth2/callback/google",
                "https://[::ffff:127.0.0.2]/oauth2/callback/google",
                "https://staging.example.test:badport/oauth2/callback/google",
                "https://staging.example.test/bad path"
        );
        for (String bad : badRedirects) {
            Map<String, Object> props = baseValidProps();
            props.put("GOOGLE_REDIRECT_URI", bad);
            BeanCreationException ex = assertThrows(
                    BeanCreationException.class,
                    () -> bootValidator(new String[]{"staging"}, props),
                    "Expected redirect rejection: " + bad);
            if (!"https://".equals(bad)) {
                assertFalse(ex.getMostSpecificCause().getMessage().contains(bad));
            }
        }

        List<String> badSupabaseUrls = List.of(
                "https://",
                "http://staging-project.supabase.co",
                "https://user:pass@staging-project.supabase.co",
                "https://staging-project.supabase.co/",
                "https://staging-project.supabase.co/rest/v1",
                "https://staging-project.supabase.co?x=1",
                "https://staging-project.supabase.co#frag",
                "https://staging-project.supabase.co:badport",
                "https://bad host.supabase.co"
        );
        for (String bad : badSupabaseUrls) {
            Map<String, Object> props = baseValidProps();
            props.put("SUPABASE_URL", bad);
            BeanCreationException ex = assertThrows(
                    BeanCreationException.class,
                    () -> bootValidator(new String[]{"prod"}, props),
                    "Expected Supabase URL rejection: " + bad);
            if (!"https://".equals(bad)) {
                assertFalse(ex.getMostSpecificCause().getMessage().contains(bad));
            }
        }

        // Local dev (no staging/prod/production profile, strict=false) remains usable with warning only
        Map<String, Object> dev = baseValidProps();
        dev.put("GOOGLE_REDIRECT_URI", "http://localhost:8080/oauth2/callback/google");
        dev.remove("SUPABASE_URL");
        try (AnnotationConfigApplicationContext devCtx = bootValidator(new String[]{}, dev)) {
            assertTrue(devCtx.getDefaultListableBeanFactory().containsSingleton("tokenSecretsValidator"));
        }
    }
}
