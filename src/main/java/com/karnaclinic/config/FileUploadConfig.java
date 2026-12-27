package com.karnaclinic.config;

import org.springframework.context.annotation.Configuration;
import org.springframework.web.servlet.config.annotation.ResourceHandlerRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

/**
 * Spring MVC configuration exposing uploaded files from the local {@code uploads/} directory.
 *
 * <p>Architectural role: Supplements upload endpoints in {@code AppointmentController}
 * and {@code DoctorController} so saved files can be retrieved directly over HTTP.</p>
 *
 * <p><b>Duplicate mapping / security note:</b> This handler duplicates the identical
 * {@code /uploads/**} mapping already declared in {@link WebConfig#addResourceHandlers}.
 * Because all routes are permitted in {@link SecurityConfig}, any file stored under
 * {@code uploads/} is publicly readable without authentication.</p>
 */
@Configuration
public class FileUploadConfig implements WebMvcConfigurer {

    /**
     * Routes HTTP GET requests matching {@code /uploads/**} to the local filesystem
     * directory {@code file:uploads/}.
     *
     * @param registry Spring MVC's resource handler registry
     */
    @Override
    public void addResourceHandlers(ResourceHandlerRegistry registry) {
        // Phase 2.7 (P23-HIGH-01): Local /uploads/** exposure disabled. Medical reports
        // and doctor images are served exclusively through Supabase Storage.
    }
}