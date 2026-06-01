package com.karnaclinic.service;

import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;

import com.karnaclinic.entity.AdminSettings;
import com.karnaclinic.repository.AdminSettingsRepository;

import lombok.RequiredArgsConstructor;

@Service
@RequiredArgsConstructor
public class AdminSettingsService {

    private final AdminSettingsRepository adminSettingsRepository;

    private final PasswordEncoder passwordEncoder;

    /**
     * Get Admin Settings
     */
    public AdminSettings getAdminSettings() {

        return adminSettingsRepository
                .findById(1L)
                .orElseThrow(() ->
                        new RuntimeException(
                                "Admin settings not found"
                        )
                );
    }

    /**
     * Update Admin Username & Password
     */
    public AdminSettings updateAdminSettings(
            String username,
            String password
    ) {

        AdminSettings adminSettings =
                adminSettingsRepository
                        .findById(1L)
                        .orElseThrow(() ->
                                new RuntimeException(
                                        "Admin settings not found"
                                )
                        );

        adminSettings.setUsername(username);

        // Encrypt password before saving
        adminSettings.setPassword(
                passwordEncoder.encode(password)
        );

        return adminSettingsRepository.save(
                adminSettings
        );
    }

    /**
     * Validate Admin Login
     */
    public boolean validateLogin(
            String username,
            String password
    ) {

        AdminSettings admin =
                adminSettingsRepository
                        .findById(1L)
                        .orElseThrow(() ->
                                new RuntimeException(
                                        "Admin settings not found"
                                )
                        );

        return admin.getUsername().equals(username)
                &&
                passwordEncoder.matches(
                        password,
                        admin.getPassword()
                );
    }
}