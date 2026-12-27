package com.karnaclinic.config;

import java.net.URI;
import java.util.ArrayList;
import java.util.List;

import org.springframework.beans.factory.annotation.Value;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.security.config.annotation.method.configuration.EnableMethodSecurity;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.authentication.UsernamePasswordAuthenticationFilter;
import org.springframework.web.cors.CorsConfiguration;
import org.springframework.web.cors.CorsConfigurationSource;
import org.springframework.web.cors.UrlBasedCorsConfigurationSource;

import com.karnaclinic.repository.AppointmentRepository;
import com.karnaclinic.security.BearerTokenAuthFilter;
import com.karnaclinic.security.ReportUploadAuthPreFilter;
import com.karnaclinic.service.MeetingAccessService;
import com.karnaclinic.service.ReportAccessService;

import lombok.RequiredArgsConstructor;

/**
 * Spring Security configuration enforcing stateless Bearer-token authentication and
 * role-based authorization (RBAC) across Karna Clinic REST endpoints.
 *
 * <p><b>Why specific public routes remain open:</b></p>
 * <ul>
 *   <li>Google OAuth callback ({@code GET /oauth2/callback/google}) must be reachable by
 *       Google's browser redirect; it is protected instead by a single-use, random-nonce,
 *       admin-bound HMAC CSRF {@code state} validated in {@code GoogleOAuthService}.</li>
 *   <li>Meeting access ({@code GET /api/appointments/{id}/meeting}) enforces authorization
 *       inside {@code MeetingController} so patients holding an appointment-scoped HMAC
 *       capability token can join alongside authenticated admins and owning doctors.</li>
 *   <li>Razorpay and WhatsApp webhooks stay public and authenticate via HMAC signatures.</li>
 * </ul>
 */
@Configuration
@EnableMethodSecurity
@RequiredArgsConstructor
public class SecurityConfig {

    public static final String DEFAULT_CORS_ALLOWED_ORIGINS =
            "http://localhost:5173,https://karna-clinic-frontend.vercel.app,https://karnaclinic.com,https://www.karnaclinic.com";

    private final BearerTokenAuthFilter bearerTokenAuthFilter;
    private final AppointmentRepository appointmentRepository;
    private final MeetingAccessService meetingAccessService;
    private final ReportAccessService reportAccessService;

    @Value("${cors.allowed-origins:" + DEFAULT_CORS_ALLOWED_ORIGINS + "}")
    private String corsAllowedOrigins = DEFAULT_CORS_ALLOWED_ORIGINS;

    @Bean
    public SecurityFilterChain securityFilterChain(HttpSecurity http) throws Exception {

        http
                .csrf(csrf -> csrf.disable())
                .sessionManagement(sm -> sm.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .cors(cors -> cors.configurationSource(corsConfigurationSource()))
                .exceptionHandling(ex -> ex
                        .authenticationEntryPoint((req, res, authException) -> {
                            res.setStatus(HttpStatus.UNAUTHORIZED.value());
                            res.setContentType("application/json");
                            res.getWriter().write("{\"error\":\"Authentication required\"}");
                        })
                        .accessDeniedHandler((req, res, accessDeniedException) -> {
                            res.setStatus(HttpStatus.FORBIDDEN.value());
                            res.setContentType("application/json");
                            res.getWriter().write("{\"error\":\"Access denied\"}");
                        }))
                .authorizeHttpRequests(auth -> auth
                        .requestMatchers(HttpMethod.OPTIONS, "/**").permitAll()

                        // Public health, catalog, login, and patient booking entry points.
                        .requestMatchers("/", "/api/health").permitAll()
                        .requestMatchers(HttpMethod.GET,
                                "/api/doctors/public",
                                "/api/doctors/admin-doctor",
                                "/api/doctors/*",
                                "/api/appointments/available-slots").permitAll()
                        // Prescription read/PDF routes enforce Bearer auth OR scoped RX capability token
                        // inside PrescriptionController (401 when missing, 403 when invalid/wrong owner).
                        .requestMatchers(HttpMethod.GET,
                                "/api/prescription/search/*",
                                "/api/prescription/pdf/*",
                                "/api/prescription/view/*",
                                "/api/prescription/*").permitAll()
                        .requestMatchers(HttpMethod.POST,
                                "/api/doctor/login",
                                "/api/admin/settings/login",
                                "/api/appointments",
                                "/api/payment/create-order",
                                "/api/payment/verify",
                                "/api/payment/webhook",
                                "/api/whatsapp/webhook").permitAll()
                        .requestMatchers(HttpMethod.GET, "/api/whatsapp/webhook").permitAll()

                        // Google redirect callback — authorized by single-use nonce-bound CSRF state.
                        .requestMatchers(HttpMethod.GET, "/oauth2/callback/google").permitAll()

                        // Appointment-scoped endpoints enforcing Bearer auth (admin/owning doctor)
                        // OR owning patient capability token inside their controllers (401/403 on fail).
                        .requestMatchers(HttpMethod.POST,
                                "/api/appointments/*/reports",
                                "/api/appointments/*/reports/verification/request",
                                "/api/appointments/*/reports/verification/verify").permitAll()
                        .requestMatchers(HttpMethod.GET,
                                "/api/appointments/*/reports",
                                "/api/appointments/*/reports/*/access",
                                "/api/appointments/*/meeting").permitAll()

                        // Admin-only OAuth, retry, appointment management, settings, and doctor CRUD routes.
                        .requestMatchers(
                                "/api/admin/google/oauth/**",
                                "/api/appointments/all",
                                "/api/appointments/recent",
                                "/api/appointments/dashboard/stats",
                                "/api/appointments/*/meeting/retry",
                                "/api/admin/settings",
                                "/api/admin/consultations/**",
                                "/api/payment/admin/**",
                                "/api/doctors/admin/**").hasRole("ADMIN")
                        .requestMatchers(HttpMethod.PUT, "/api/appointments/*/status").hasRole("ADMIN")
                        .requestMatchers(HttpMethod.DELETE,
                                "/api/appointments/*",
                                "/api/appointments/*/reports/*").hasRole("ADMIN")

                        // Doctor & Admin routes (controllers further enforce per-doctor/per-appointment ownership).
                        .requestMatchers(
                                "/api/appointments/doctor/**",
                                "/api/doctor/**",
                                "/api/prescription/doctor/**").hasAnyRole("ADMIN", "DOCTOR")
                        .requestMatchers(HttpMethod.GET, "/api/appointments/*").hasAnyRole("ADMIN", "DOCTOR")
                        .requestMatchers(HttpMethod.PUT, "/api/appointments/*/reschedule").hasAnyRole("ADMIN", "DOCTOR")
                        .requestMatchers(HttpMethod.POST, "/api/prescription", "/api/prescription/save").hasAnyRole("ADMIN", "DOCTOR")

                        .anyRequest().authenticated())
                .addFilterBefore(bearerTokenAuthFilter, UsernamePasswordAuthenticationFilter.class)
                // Pre-multipart authorization strictly for POST /api/appointments/{id}/reports:
                // rejects unauthorized uploads before StandardServletMultipartResolver buffers bodies.
                // Not annotated @Component so it executes exactly once inside this security chain.
                .addFilterAfter(
                        new ReportUploadAuthPreFilter(
                                appointmentRepository,
                                meetingAccessService,
                                reportAccessService),
                        BearerTokenAuthFilter.class);

        return http.build();
    }

    @Bean
    public CorsConfigurationSource corsConfigurationSource() {
        return buildCorsConfigurationSource(corsAllowedOrigins);
    }

    /**
     * Parses explicit comma-separated origins for CORS while preserving credentials and
     * exposed auth headers. Rejects blank configurations and wildcard {@code '*'} entries
     * because browsers/Spring Security prohibit credentialed wildcard CORS (Phase 2.7.4).
     */
    public static CorsConfigurationSource buildCorsConfigurationSource(String rawOrigins) {
        List<String> origins = parseAllowedOrigins(rawOrigins);

        CorsConfiguration configuration = new CorsConfiguration();
        configuration.setAllowedOrigins(origins);
        configuration.setAllowedMethods(List.of("GET", "POST", "PUT", "DELETE", "OPTIONS"));
        configuration.setAllowedHeaders(List.of("*"));
        configuration.setAllowCredentials(true);
        configuration.setExposedHeaders(List.of("Authorization", "X-Report-Token"));

        UrlBasedCorsConfigurationSource source = new UrlBasedCorsConfigurationSource();
        source.registerCorsConfiguration("/**", configuration);
        return source;
    }

    static List<String> parseAllowedOrigins(String rawOrigins) {
        if (rawOrigins == null || rawOrigins.isBlank()) {
            throw new IllegalStateException("CORS_ALLOWED_ORIGINS must not be blank.");
        }
        // Reject empty entries as well as leading, trailing, and consecutive commas (Phase 2.7.5.1).
        String[] parts = rawOrigins.split(",", -1);
        List<String> origins = new ArrayList<>(parts.length);
        for (String part : parts) {
            String origin = part.trim();
            if (origin.isEmpty()) {
                throw new IllegalStateException(
                        "CORS_ALLOWED_ORIGINS must not contain empty entries or leading/trailing/consecutive commas.");
            }
            origins.add(origin);
        }
        for (String origin : origins) {
            if (origin.contains("*") || "null".equalsIgnoreCase(origin)) {
                throw new IllegalStateException(
                        "CORS_ALLOWED_ORIGINS must not contain wildcard '*' or 'null' origins when allowCredentials is enabled.");
            }
            if (origin.chars().anyMatch(Character::isWhitespace)) {
                throw new IllegalStateException("CORS_ALLOWED_ORIGINS entries must not contain whitespace.");
            }
            final URI uri;
            try {
                uri = URI.create(origin);
            } catch (IllegalArgumentException ex) {
                throw new IllegalStateException("CORS_ALLOWED_ORIGINS contains a malformed origin URI.");
            }
            String scheme = uri.getScheme();
            if (scheme == null || (!"http".equalsIgnoreCase(scheme) && !"https".equalsIgnoreCase(scheme))) {
                throw new IllegalStateException(
                        "CORS_ALLOWED_ORIGINS entries must specify an explicit http or https scheme.");
            }
            String host = uri.getHost();
            if (host == null || host.isBlank()) {
                throw new IllegalStateException("CORS_ALLOWED_ORIGINS entries must include a valid host.");
            }
            if (uri.getRawUserInfo() != null) {
                throw new IllegalStateException("CORS_ALLOWED_ORIGINS entries must not contain user information.");
            }
            if (uri.getRawPath() != null && !uri.getRawPath().isEmpty()) {
                throw new IllegalStateException("CORS_ALLOWED_ORIGINS entries must not include a path or trailing slash.");
            }
            if (uri.getRawQuery() != null || uri.getRawFragment() != null) {
                throw new IllegalStateException("CORS_ALLOWED_ORIGINS entries must not include query strings or fragments.");
            }
            int port = uri.getPort();
            if (port != -1 && (port < 1 || port > 65535)) {
                throw new IllegalStateException("CORS_ALLOWED_ORIGINS entries must use a valid port (1-65535).");
            }
            String authority = uri.getRawAuthority();
            if (authority != null && !authority.isEmpty() && !authority.endsWith("]")) {
                int colonIdx = authority.lastIndexOf(':');
                if (colonIdx > -1) {
                    String portPart = authority.substring(colonIdx + 1);
                    if (portPart.isEmpty() || !portPart.matches("[0-9]+")) {
                        throw new IllegalStateException("CORS_ALLOWED_ORIGINS entries must use a valid numeric port.");
                    }
                }
            }
        }
        return origins;
    }
}
