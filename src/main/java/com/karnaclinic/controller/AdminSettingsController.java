package com.karnaclinic.controller;

import java.util.HashMap;
import java.util.Map;

import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import com.karnaclinic.entity.AdminSettings;
import com.karnaclinic.security.AuthTokenService;
import com.karnaclinic.service.AdminSettingsService;

import lombok.RequiredArgsConstructor;

/**
 * REST controller managing legacy administrator credential settings and login under
 * {@code /api/admin/settings}.
 *
 * <p>Architectural role: Exposes read/update/login operations backed by
 * {@link AdminSettingsService} using Lombok constructor injection.</p>
 *
 * <p><b>Security limitations:</b> Although {@link #getSettings()} projects only
 * {@code username} into the response map (avoiding password exposure on GET), both
 * {@code PUT /api/admin/settings} and {@code POST /api/admin/settings/login} are
 * unauthenticated under {@code SecurityConfig}'s {@code permitAll()} policy, allowing any
 * caller to overwrite admin credentials.</p>
 */
@RestController
@RequestMapping("/api/admin/settings")
@RequiredArgsConstructor
public class AdminSettingsController {

    private final AdminSettingsService adminSettingsService;

    private final AuthTokenService authTokenService;

    /**
     * Get Current Admin Settings
     */
    @GetMapping
    public ResponseEntity<Map<String, Object>> getSettings() {

        AdminSettings settings =
                adminSettingsService.getAdminSettings();

        Map<String, Object> response =
                new HashMap<>();

        response.put(
                "username",
                settings.getUsername()
        );

        return ResponseEntity.ok(response);
    }

    /**
     * Update Username & Password
     */
    @PutMapping
    public ResponseEntity<Map<String, String>> updateSettings(
            @RequestBody AdminSettings request
    ) {

        adminSettingsService.updateAdminSettings(
                request.getUsername(),
                request.getPassword()
        );

        Map<String, String> response =
                new HashMap<>();

        response.put(
                "message",
                "Admin settings updated successfully"
        );

        return ResponseEntity.ok(response);
    }

    /**
     * Admin Login
     */
    @PostMapping("/login")
    public ResponseEntity<?> login(
            @RequestBody AdminSettings request
    ) {

        boolean valid = adminSettingsService.validateLogin(
                request.getUsername(),
                request.getPassword()
        );

        if (valid) {
            // Bind stateless HMAC Bearer token to an irreversible credential stamp so any
            // subsequent username/password change revokes old admin tokens immediately (P26BR-MED-01).
            AdminSettings current = adminSettingsService.getAdminSettings();
            String subject = authTokenService.buildAdminSubject(
                    current.getUsername(), current.getPassword());
            String token = authTokenService.issueToken(subject, "ADMIN");
            Map<String, String> response = new HashMap<>();
            response.put("status", "SUCCESS");
            response.put("role", "ADMIN");
            response.put("token", token);
            return ResponseEntity.ok(response);
        }

        return ResponseEntity.status(401)
                .body("Invalid Username or Password");
    }
}