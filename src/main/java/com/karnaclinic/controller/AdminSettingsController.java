package com.karnaclinic.controller;

import java.util.HashMap;
import java.util.Map;

import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import com.karnaclinic.entity.AdminSettings;
import com.karnaclinic.service.AdminSettingsService;

import lombok.RequiredArgsConstructor;

@RestController
@RequestMapping("/api/admin/settings")
@RequiredArgsConstructor
@CrossOrigin(origins = {"http://localhost:5173",
        "https://your-vercel-app.vercel.app","*"})
public class AdminSettingsController {

    private final AdminSettingsService adminSettingsService;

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
    
    @PostMapping("/login")
    public ResponseEntity<?> login(
            @RequestBody AdminSettings request
    ) {

        boolean valid = adminSettingsService.validateLogin(
                request.getUsername(),
                request.getPassword()
        );

        if (valid) {
            return ResponseEntity.ok("SUCCESS");
        }

        return ResponseEntity.badRequest()
                .body("Invalid Username or Password");
    }
}