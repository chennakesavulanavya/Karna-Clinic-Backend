package com.karnaclinic.repository;

import java.util.Optional;

import org.springframework.data.jpa.repository.JpaRepository;

import com.karnaclinic.entity.AdminSettings;

public interface AdminSettingsRepository
        extends JpaRepository<AdminSettings, Long> {

    Optional<AdminSettings> findByUsername(
            String username
    );
}