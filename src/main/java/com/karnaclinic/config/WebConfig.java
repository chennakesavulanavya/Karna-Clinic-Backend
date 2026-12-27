package com.karnaclinic.config;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.web.client.RestTemplate;
import org.springframework.web.servlet.config.annotation.ResourceHandlerRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

/**
 * General Spring MVC infrastructure configuration for static uploaded files and HTTP clients.
 *
 * <p>Architectural role: Implements {@link WebMvcConfigurer} to expose locally stored
 * uploads via HTTP and provides a shared {@link RestTemplate} bean for outbound REST calls.</p>
 */
@Configuration
public class WebConfig implements WebMvcConfigurer {

	/**
	 * Maps public HTTP requests under {@code /uploads/**} to the local {@code uploads/}
	 * directory relative to the application working directory.
	 *
	 * <p><b>Overlap and security notes:</b> {@link FileUploadConfig} registers this exact
	 * same resource handler mapping. Because {@link SecurityConfig} permits all requests,
	 * uploaded files (including patient medical reports saved by
	 * {@code AppointmentController#uploadMedicalReports}) are served without authentication.
	 * Also note that container-local disk storage is ephemeral on cloud hosts.</p>
	 *
	 * @param registry Spring MVC's resource handler registry
	 */
	@Override
	public void addResourceHandlers(ResourceHandlerRegistry registry) {
		// Phase 2.7 (P23-HIGH-01): Local /uploads/** exposure disabled. Medical reports
		// and doctor images are served exclusively through Supabase Storage.
	}

	public static final int HTTP_CONNECT_TIMEOUT_MS = 10_000;
	public static final int HTTP_READ_TIMEOUT_MS = 15_000;

	/**
	 * Registers a reusable {@link RestTemplate} bean with explicit connect/read timeouts
	 * so outbound API stalls (e.g., Meta WhatsApp Cloud API) cannot pin Tomcat worker
	 * threads indefinitely (Phase 2.7.4).
	 *
	 * @return a timeout-configured {@link RestTemplate} instance
	 */
	@Bean
	public RestTemplate restTemplate() {
		SimpleClientHttpRequestFactory factory = new SimpleClientHttpRequestFactory();
		factory.setConnectTimeout(HTTP_CONNECT_TIMEOUT_MS);
		factory.setReadTimeout(HTTP_READ_TIMEOUT_MS);
		return new RestTemplate(factory);
	}

}