package com.karnaclinic.config;

import org.springframework.context.annotation.Configuration;

/**
 * Legacy MVC CORS configuration class retained as an empty placeholder.
 *
 * <p><b>Phase 2.7.5 (P274R-HIGH-01):</b> Global CORS policy is consolidated into a single
 * source of truth inside {@link SecurityConfig#corsConfigurationSource()} (driven by
 * {@code CORS_ALLOWED_ORIGINS}). Duplicate MVC {@code addCorsMappings} rules and
 * controller-level {@code @CrossOrigin} annotations were removed so staging origins
 * are never rejected inside Spring MVC after passing Spring Security.</p>
 */
@Configuration
public class CorsConfig {
}