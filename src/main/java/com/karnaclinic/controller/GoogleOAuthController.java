package com.karnaclinic.controller;

import java.net.URI;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.regex.Pattern;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import com.karnaclinic.entity.DoctorRole;
import com.karnaclinic.repository.DoctorRepository;
import com.karnaclinic.service.GoogleCalendarGateway.GoogleApiException;
import com.karnaclinic.service.GoogleOAuthService;

import java.util.LinkedHashMap;

/**
 * Admin endpoints managing the clinic's Google OAuth 2.0 Calendar connection.
 *
 * <p><b>Defense in depth &amp; designated admin policy (P3543-MED-01):</b></p>
 * <ul>
 *   <li>All management routes require {@code ROLE_ADMIN} in {@code SecurityConfig} and
 *       method-level {@code @PreAuthorize("hasRole('ADMIN')")}.</li>
 *   <li>Connecting or disconnecting the clinic Google Calendar account is restricted
 *       strictly to the active designated admin doctor ({@code doctors.active = TRUE},
 *       {@code role = ADMIN}, {@code is_admin = TRUE}). Legacy {@code admin_settings}
 *       tokens ({@code admin:<stamp>}) may view safe read-only status metadata (no tokens)
 *       but are rejected with HTTP {@code 403} on {@code authorize} and {@code disconnect}.</li>
 *   <li>{@code /oauth2/callback/google} remains reachable for Google's browser redirect,
 *       relying on {@code GoogleOAuthService}'s durable, single-use, admin-bound HMAC
 *       CSRF {@code state} as its authorization boundary.</li>
 * </ul>
 *
 * <p><b>Safe Admin UI return flow (Phase 3.5.42):</b> When {@code FRONTEND_URL} is a
 * valid {@code http(s)://} origin, the callback redirects the browser strictly back to
 * {@code {FRONTEND_URL}/admin/settings?googleCalendar=connected} (or
 * {@code ?googleCalendar=error&reason=<SANITIZED_CODE>}). Never leaks tokens, secrets,
 * or raw exception messages, and never trusts client-supplied redirect targets.</p>
 */
@RestController
public class GoogleOAuthController {

    private static final Pattern SAFE_REASON_PATTERN = Pattern.compile("[A-Z0-9_]{1,40}");

    private final GoogleOAuthService googleOAuthService;
    private final DoctorRepository doctorRepository;
    private final String frontendOrigin;

    @Autowired
    public GoogleOAuthController(
            GoogleOAuthService googleOAuthService,
            DoctorRepository doctorRepository,
            @Value("${FRONTEND_URL:}") String frontendUrl) {
        this.googleOAuthService = googleOAuthService;
        this.doctorRepository = doctorRepository;
        this.frontendOrigin = extractSafeOrigin(frontendUrl);
    }

    /** Backwards-compatible constructor preserving plain-text callback responses. */
    public GoogleOAuthController(GoogleOAuthService googleOAuthService, DoctorRepository doctorRepository) {
        this(googleOAuthService, doctorRepository, "");
    }

    @PreAuthorize("hasRole('ADMIN')")
    @GetMapping("/api/admin/google/oauth/status")
    public ResponseEntity<Map<String, Object>> getStatus(Authentication authentication) {
        Map<String, Object> safeStatus = new LinkedHashMap<>(googleOAuthService.getSafeStatus());
        safeStatus.put("canManageConnection", isDesignatedAdminDoctor(authentication));
        return ResponseEntity.ok(safeStatus);
    }

    @PreAuthorize("hasRole('ADMIN')")
    @GetMapping("/api/admin/google/oauth/authorize")
    public ResponseEntity<Map<String, String>> getAuthorizeUrl(Authentication authentication) {
        if (authentication == null || !authentication.isAuthenticated()) {
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED)
                    .body(Map.of("error", "Admin authentication required."));
        }
        if (!isDesignatedAdminDoctor(authentication)) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN)
                    .body(Map.of("error", "Only the designated admin doctor may connect Google Calendar."));
        }
        String url = googleOAuthService.buildAuthorizationUrl(authentication.getName());
        return ResponseEntity.ok(Map.of("authorizationUrl", url));
    }

    @GetMapping("/oauth2/callback/google")
    public ResponseEntity<String> handleCallback(
            @RequestParam(required = false) String code,
            @RequestParam(required = false) String state,
            @RequestParam(required = false) String error) {
        if (error != null && !error.isBlank()) {
            String reason = "access_denied".equalsIgnoreCase(error.trim()) ? "ACCESS_DENIED" : "OAUTH_DENIED";
            return redirectOrPlain(
                    false,
                    reason,
                    HttpStatus.BAD_REQUEST,
                    "Google OAuth authorization was denied or failed.");
        }
        try {
            googleOAuthService.handleOAuthCallback(code, state);
            return redirectOrPlain(
                    true,
                    null,
                    HttpStatus.OK,
                    "Google Calendar connected successfully. You may close this window.");
        } catch (GoogleApiException ex) {
            String safeCode = sanitizeReason(ex.getErrorCode());
            return redirectOrPlain(
                    false,
                    safeCode,
                    HttpStatus.BAD_REQUEST,
                    "Google OAuth connection failed (" + safeCode + ").");
        }
    }

    @PreAuthorize("hasRole('ADMIN')")
    @PostMapping("/api/admin/google/oauth/disconnect")
    public ResponseEntity<Map<String, Object>> disconnect(Authentication authentication) {
        if (authentication == null || !authentication.isAuthenticated()) {
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED)
                    .body(Map.of("error", "Admin authentication required."));
        }
        if (!isDesignatedAdminDoctor(authentication)) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN)
                    .body(Map.of("error", "Only the designated admin doctor may disconnect Google Calendar."));
        }
        return ResponseEntity.ok(googleOAuthService.disconnect(authentication.getName()));
    }

    /**
     * Enforces the clinic's single designated admin doctor policy for mutating Google
     * Calendar OAuth operations (P3543-MED-01). Rejects legacy {@code admin:<stamp>}
     * accounts without altering authentication for any unrelated admin feature.
     */
    private boolean isDesignatedAdminDoctor(Authentication authentication) {
        if (authentication == null || !authentication.isAuthenticated() || authentication.getName() == null) {
            return false;
        }
        String subject = authentication.getName().trim();
        if (subject.isEmpty() || subject.startsWith("admin:")) {
            return false;
        }
        final Long doctorId;
        try {
            doctorId = Long.valueOf(subject);
        } catch (NumberFormatException ex) {
            return false;
        }
        return doctorRepository.findById(doctorId)
                .filter(d -> Boolean.TRUE.equals(d.getActive()))
                .filter(d -> d.getRole() == DoctorRole.ADMIN)
                .filter(d -> Boolean.TRUE.equals(d.getIsAdmin()))
                .isPresent();
    }

    private ResponseEntity<String> redirectOrPlain(
            boolean success,
            String reason,
            HttpStatus fallbackStatus,
            String fallbackBody) {
        if (frontendOrigin == null) {
            return ResponseEntity.status(fallbackStatus).body(fallbackBody);
        }
        String target = success
                ? frontendOrigin + "/admin/settings?googleCalendar=connected"
                : frontendOrigin + "/admin/settings?googleCalendar=error&reason="
                        + URLEncoder.encode(sanitizeReason(reason), StandardCharsets.UTF_8);
        HttpHeaders headers = new HttpHeaders();
        headers.setLocation(URI.create(target));
        return ResponseEntity.status(HttpStatus.FOUND).headers(headers).body("");
    }

    private String sanitizeReason(String raw) {
        if (raw == null || raw.isBlank()) {
            return "OAUTH_FAILED";
        }
        String upper = raw.trim().toUpperCase(java.util.Locale.ENGLISH);
        return SAFE_REASON_PATTERN.matcher(upper).matches() ? upper : "OAUTH_FAILED";
    }

    private String extractSafeOrigin(String rawUrl) {
        if (rawUrl == null || rawUrl.isBlank()) {
            return null;
        }
        String trimmed = rawUrl.trim();
        if (trimmed.chars().anyMatch(Character::isWhitespace)) {
            return null;
        }
        try {
            URI uri = URI.create(trimmed);
            String scheme = uri.getScheme();
            String host = uri.getHost();
            if (scheme == null || host == null || host.isBlank()
                    || (!"https".equalsIgnoreCase(scheme) && !"http".equalsIgnoreCase(scheme))
                    || uri.getRawUserInfo() != null
                    || uri.getRawFragment() != null) {
                return null;
            }
            int port = uri.getPort();
            String portPart = port != -1 ? ":" + port : "";
            return scheme.toLowerCase(java.util.Locale.ENGLISH) + "://" + host + portPart;
        } catch (IllegalArgumentException ex) {
            return null;
        }
    }
}
