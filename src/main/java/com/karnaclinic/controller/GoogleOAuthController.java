package com.karnaclinic.controller;

import java.util.Map;

import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import com.karnaclinic.service.GoogleCalendarGateway.GoogleApiException;
import com.karnaclinic.service.GoogleOAuthService;

import lombok.RequiredArgsConstructor;

/**
 * Admin endpoints managing the clinic's Google OAuth 2.0 Calendar connection.
 *
 * <p><b>Defense in depth:</b> Protected both by {@code SecurityConfig} URL rules and
 * method-level {@code @PreAuthorize("hasRole('ADMIN')")} on status, authorize, and
 * disconnect. {@code /oauth2/callback/google} remains reachable for Google's browser
 * redirect, relying on {@code GoogleOAuthService}'s single-use, random-nonce, admin-bound
 * HMAC CSRF {@code state} as its authorization boundary.</p>
 */
@RestController
@RequiredArgsConstructor
public class GoogleOAuthController {

    private final GoogleOAuthService googleOAuthService;

    @PreAuthorize("hasRole('ADMIN')")
    @GetMapping("/api/admin/google/oauth/status")
    public ResponseEntity<Map<String, Object>> getStatus() {
        return ResponseEntity.ok(googleOAuthService.getSafeStatus());
    }

    @PreAuthorize("hasRole('ADMIN')")
    @GetMapping("/api/admin/google/oauth/authorize")
    public ResponseEntity<Map<String, String>> getAuthorizeUrl(Authentication authentication) {
        if (authentication == null || !authentication.isAuthenticated()) {
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED)
                    .body(Map.of("error", "Admin authentication required."));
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
            return ResponseEntity.status(HttpStatus.BAD_REQUEST)
                    .body("Google OAuth authorization was denied or failed.");
        }
        try {
            googleOAuthService.handleOAuthCallback(code, state);
            return ResponseEntity.ok("Google Calendar connected successfully. You may close this window.");
        } catch (GoogleApiException ex) {
            return ResponseEntity.status(HttpStatus.BAD_REQUEST)
                    .body("Google OAuth connection failed (" + ex.getErrorCode() + ").");
        }
    }

    @PreAuthorize("hasRole('ADMIN')")
    @PostMapping("/api/admin/google/oauth/disconnect")
    public ResponseEntity<Map<String, Object>> disconnect(Authentication authentication) {
        if (authentication == null || !authentication.isAuthenticated()) {
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED)
                    .body(Map.of("error", "Admin authentication required."));
        }
        return ResponseEntity.ok(googleOAuthService.disconnect(authentication.getName()));
    }
}
