package com.karnaclinic.service;

import java.util.Map;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.stereotype.Service;
import org.springframework.web.client.RestClientException;
import org.springframework.web.client.RestTemplate;

/**
 * Backend-only Supabase Storage REST client using the {@code service_role} key
 * (P23-HIGH-01, P23-MED-06, Phase 2.7).
 *
 * <p><b>Security rules:</b></p>
 * <ul>
 *   <li>{@code SUPABASE_SERVICE_ROLE_KEY} stays strictly on the backend and is <b>never</b>
 *       returned to React or logged.</li>
 *   <li>Fails closed whenever {@code SUPABASE_URL} or {@code SUPABASE_SERVICE_ROLE_KEY}
 *       is missing or non-HTTPS (never falls back to ephemeral local disk).</li>
 *   <li>Never logs signed URLs, object keys containing sensitive metadata, or file bytes.</li>
 *   <li>{@link #deleteObject} exists solely for rollback compensation if a database
 *       insert fails immediately after upload — committed medical reports are never
 *       automatically deleted.</li>
 * </ul>
 */
@Service
public class SupabaseStorageService {

    private static final Logger log = LoggerFactory.getLogger(SupabaseStorageService.class);
    private static final int CONNECT_TIMEOUT_MS = 10_000;
    private static final int READ_TIMEOUT_MS = 30_000;

    private final String supabaseUrl;
    private final String serviceRoleKey;
    private final String medicalReportsBucket;
    private final String doctorImagesBucket;
    private final RestTemplate restTemplate;

    @Autowired
    public SupabaseStorageService(
            @Value("${supabase.url:${SUPABASE_URL:}}") String supabaseUrl,
            @Value("${supabase.service-role-key:${SUPABASE_SERVICE_ROLE_KEY:}}") String serviceRoleKey,
            @Value("${supabase.storage.medical-reports-bucket:${SUPABASE_MEDICAL_REPORTS_BUCKET:medical-reports}}")
            String medicalReportsBucket,
            @Value("${supabase.storage.doctor-images-bucket:${SUPABASE_DOCTOR_IMAGES_BUCKET:doctor-images}}")
            String doctorImagesBucket) {
        this(
                supabaseUrl,
                serviceRoleKey,
                medicalReportsBucket,
                doctorImagesBucket,
                buildTimeoutRestTemplate());
    }

    /** Constructor allowing mocked {@link RestTemplate} in unit tests. */
    public SupabaseStorageService(
            String supabaseUrl,
            String serviceRoleKey,
            String medicalReportsBucket,
            String doctorImagesBucket,
            RestTemplate restTemplate) {
        this.supabaseUrl = normalizeBaseUrl(supabaseUrl);
        this.serviceRoleKey = serviceRoleKey != null ? serviceRoleKey.trim() : "";
        this.medicalReportsBucket = medicalReportsBucket != null ? medicalReportsBucket.trim() : "medical-reports";
        this.doctorImagesBucket = doctorImagesBucket != null ? doctorImagesBucket.trim() : "doctor-images";
        this.restTemplate = restTemplate;
    }

    public String getMedicalReportsBucket() {
        return medicalReportsBucket;
    }

    public String getDoctorImagesBucket() {
        return doctorImagesBucket;
    }

    public boolean isConfigured() {
        return !supabaseUrl.isBlank() && !serviceRoleKey.isBlank() && supabaseUrl.startsWith("https://");
    }

    /** Uploads bytes into a private bucket with {@code x-upsert: false}. */
    public void uploadPrivateObject(String bucket, String objectKey, byte[] content, String contentType) {
        ensureConfigured();
        validateBucketAndKey(bucket, objectKey);
        String url = supabaseUrl + "/storage/v1/object/" + bucket + "/" + objectKey;

        HttpHeaders headers = baseServiceHeaders();
        headers.setContentType(MediaType.parseMediaType(contentType));
        headers.set("x-upsert", "false");

        try {
            ResponseEntity<String> response = restTemplate.exchange(
                    url, HttpMethod.POST, new HttpEntity<>(content, headers), String.class);
            if (!response.getStatusCode().is2xxSuccessful()) {
                throw new IllegalStateException("Storage upload failed.");
            }
        } catch (RestClientException ex) {
            log.warn("Supabase private storage upload failed: errorType={}", ex.getClass().getSimpleName());
            throw new IllegalStateException("Storage service is temporarily unavailable.");
        }
    }

    /** Uploads a validated doctor image into the public {@code doctor-images} bucket. */
    public String uploadPublicImage(String bucket, String objectKey, byte[] content, String contentType) {
        uploadPrivateObject(bucket, objectKey, content, contentType);
        return supabaseUrl + "/storage/v1/object/public/" + bucket + "/" + objectKey;
    }

    /** Generates a short-lived signed URL for an existing private Storage object. */
    @SuppressWarnings("unchecked")
    public String createSignedUrl(String bucket, String objectKey, int expiresInSeconds) {
        ensureConfigured();
        validateBucketAndKey(bucket, objectKey);
        if (expiresInSeconds <= 0 || expiresInSeconds > 3600) {
            throw new IllegalArgumentException("Signed URL expiry must be between 1 and 3600 seconds.");
        }

        String url = supabaseUrl + "/storage/v1/object/sign/" + bucket + "/" + objectKey;
        HttpHeaders headers = baseServiceHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);

        try {
            ResponseEntity<Map> response = restTemplate.exchange(
                    url,
                    HttpMethod.POST,
                    new HttpEntity<>(Map.of("expiresIn", expiresInSeconds), headers),
                    Map.class);
            if (!response.getStatusCode().is2xxSuccessful() || response.getBody() == null) {
                throw new IllegalStateException("Unable to generate signed report URL.");
            }
            Object rawSigned = response.getBody().get("signedURL");
            if (rawSigned == null) {
                rawSigned = response.getBody().get("signedUrl");
            }
            if (rawSigned == null || rawSigned.toString().isBlank()) {
                throw new IllegalStateException("Storage provider returned an empty signed URL.");
            }
            String signedPath = rawSigned.toString().trim();
            String resolvedUrl;
            if (signedPath.startsWith("https://")) {
                resolvedUrl = signedPath;
            } else if (signedPath.startsWith("http://")) {
                throw new IllegalStateException("Storage provider returned an insecure signed URL.");
            } else if (signedPath.startsWith("/storage/v1/")) {
                resolvedUrl = supabaseUrl + signedPath;
            } else if (signedPath.startsWith("/")) {
                resolvedUrl = supabaseUrl + "/storage/v1" + signedPath;
            } else {
                resolvedUrl = supabaseUrl + "/storage/v1/" + signedPath;
            }
            // Enforce exact HTTPS Supabase origin match (P27R-LOW-01) — never pass through external URLs.
            if (!resolvedUrl.startsWith(supabaseUrl + "/")) {
                throw new IllegalStateException("Storage provider returned an unexpected signed URL origin.");
            }
            return resolvedUrl;
        } catch (RestClientException ex) {
            log.warn("Supabase signed URL generation failed: errorType={}", ex.getClass().getSimpleName());
            throw new IllegalStateException("Storage service is temporarily unavailable.");
        }
    }

    /**
     * Best-effort cleanup used strictly for compensation when a DB insert fails right
     * after uploading a new uncommitted blob. Never used for retention/auto-deletion.
     */
    public void deleteObject(String bucket, String objectKey) {
        if (!isConfigured()) {
            return;
        }
        try {
            validateBucketAndKey(bucket, objectKey);
            String url = supabaseUrl + "/storage/v1/object/" + bucket + "/" + objectKey;
            restTemplate.exchange(url, HttpMethod.DELETE, new HttpEntity<>(baseServiceHeaders()), String.class);
        } catch (Exception ex) {
            log.warn("Supabase compensation delete failed: errorType={}", ex.getClass().getSimpleName());
        }
    }

    private void ensureConfigured() {
        if (!isConfigured()) {
            throw new IllegalStateException("Private medical report storage is not configured.");
        }
    }

    private void validateBucketAndKey(String bucket, String objectKey) {
        if (bucket == null || !bucket.matches("^[a-z0-9][a-z0-9_-]{1,62}$")) {
            throw new IllegalArgumentException("Invalid storage bucket identifier.");
        }
        if (objectKey == null || objectKey.isBlank()
                || objectKey.startsWith("/")
                || objectKey.contains("..")
                || objectKey.contains("\\")
                || objectKey.indexOf('\0') >= 0) {
            throw new IllegalArgumentException("Invalid storage object key.");
        }
    }

    private HttpHeaders baseServiceHeaders() {
        HttpHeaders headers = new HttpHeaders();
        headers.set("Authorization", "Bearer " + serviceRoleKey);
        headers.set("apikey", serviceRoleKey);
        return headers;
    }

    private static String normalizeBaseUrl(String raw) {
        if (raw == null) {
            return "";
        }
        String trimmed = raw.trim();
        while (trimmed.endsWith("/")) {
            trimmed = trimmed.substring(0, trimmed.length() - 1);
        }
        return trimmed;
    }

    private static RestTemplate buildTimeoutRestTemplate() {
        SimpleClientHttpRequestFactory factory = new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(CONNECT_TIMEOUT_MS);
        factory.setReadTimeout(READ_TIMEOUT_MS);
        return new RestTemplate(factory);
    }
}
