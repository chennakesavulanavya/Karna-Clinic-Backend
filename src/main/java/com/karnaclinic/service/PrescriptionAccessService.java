package com.karnaclinic.service;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.Base64;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Service;

import com.karnaclinic.entity.Appointment;
import com.karnaclinic.security.AuthTokenService;

/**
 * Authorization and scoped HMAC-SHA256 capability token service for prescriptions
 * (P23-CRIT-04, P25-MED-04, P26BR-MED-01).
 *
 * <p>Enforces minimum {@value AuthTokenService#MIN_SECRET_BYTES}-byte signing keys, keeps
 * {@code PRESCRIPTION_TOKEN_SECRET_PREVIOUS} and {@code LEGACY_CAPABILITY_TOKEN_SECRET}
 * strictly verify-only, and supports disabling legacy verification via
 * {@code capability.tokens.legacy-enabled=false} once the approved grace period ends.</p>
 */
@Service
public class PrescriptionAccessService {

    private static final String PURPOSE = "RX";
    private static final long TOKEN_TTL_SECONDS = 90L * 24L * 3600L; // 90 days for patient records

    private final String secret;
    private final String previousSecret;
    private final String legacyVerifySecret;
    private final boolean legacyEnabled;
    private final MeetingAccessService meetingAccessService;

    @Autowired
    public PrescriptionAccessService(
            @Value("${PRESCRIPTION_TOKEN_SECRET:${AUTH_TOKEN_SECRET:}}") String secret,
            @Value("${PRESCRIPTION_TOKEN_SECRET_PREVIOUS:}") String previousSecret,
            @Value("${LEGACY_CAPABILITY_TOKEN_SECRET:}") String legacyVerifySecret,
            @Value("${capability.tokens.legacy-enabled:true}") boolean legacyEnabled,
            MeetingAccessService meetingAccessService) {
        this.secret = secret;
        this.previousSecret = previousSecret;
        this.legacyVerifySecret = legacyVerifySecret;
        this.legacyEnabled = legacyEnabled;
        this.meetingAccessService = meetingAccessService;
    }

    /** Backwards-compatible constructor used by existing unit tests. */
    public PrescriptionAccessService(String secret, MeetingAccessService meetingAccessService) {
        this(secret, "", "", true, meetingAccessService);
    }

    /** Constructor used by rotation tests controlling {@code legacyEnabled}. */
    public PrescriptionAccessService(
            String secret,
            String previousSecret,
            String legacyVerifySecret,
            MeetingAccessService meetingAccessService) {
        this(secret, previousSecret, legacyVerifySecret, true, meetingAccessService);
    }

    /** Mints a signed, expiring patient {@code RX} token (fails closed if secret &lt; 32 bytes). */
    public String generatePatientPrescriptionToken(String appointmentId) {
        if (!hasStrongKey(secret) || appointmentId == null || appointmentId.isBlank()) {
            return null;
        }
        long expiresAt = Instant.now().getEpochSecond() + TOKEN_TTL_SECONDS;
        String payload = PURPOSE + "|" + appointmentId.trim() + "|" + expiresAt;
        String encoded = Base64.getUrlEncoder().withoutPadding()
                .encodeToString(payload.getBytes(StandardCharsets.UTF_8));
        return encoded + "." + sign(secret, encoded);
    }

    /** Verifies a patient prescription capability token against the exact {@code appointmentId}. */
    public boolean verifyPatientPrescriptionToken(String token, String expectedAppointmentId) {
        if (!hasStrongKey(secret)
                || token == null || token.isBlank()
                || expectedAppointmentId == null || expectedAppointmentId.isBlank()) {
            return false;
        }
        // Use limit -1 so trailing dots or empty components are rejected strictly.
        String[] parts = token.trim().split("\\.", -1);
        if (parts.length != 2 || parts[0].isBlank() || parts[1].isBlank()) {
            return false;
        }
        boolean sigValid = matchesSignature(secret, parts[0], parts[1])
                || (hasStrongKey(previousSecret) && matchesSignature(previousSecret, parts[0], parts[1]))
                || (legacyEnabled && hasStrongKey(legacyVerifySecret)
                        && matchesSignature(legacyVerifySecret, parts[0], parts[1]));
        if (!sigValid) {
            return false;
        }
        try {
            String decoded = new String(
                    Base64.getUrlDecoder().decode(parts[0]),
                    StandardCharsets.UTF_8);
            String[] fields = decoded.split("\\|", -1);
            if (fields.length != 3
                    || !PURPOSE.equals(fields[0])
                    || fields[1].isBlank()
                    || fields[2].isBlank()) {
                return false;
            }
            long expiresAt = Long.parseLong(fields[2]);
            return expectedAppointmentId.trim().equals(fields[1])
                    && Instant.now().getEpochSecond() <= expiresAt;
        } catch (Exception ex) {
            return false;
        }
    }

    /** Returns {@code true} when an authenticated admin or doctor principal is present. */
    public boolean hasAuthenticatedUser() {
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        return auth != null && auth.isAuthenticated() && !"anonymousUser".equals(auth.getPrincipal());
    }

    /** Authorizes read/PDF access for {@code appointmentId} (admin, owning doctor, or valid {@code RX} token). */
    public boolean canReadPrescription(String appointmentId, Appointment appointment, String token) {
        if (meetingAccessService.isAuthenticatedAdmin()) {
            return true;
        }
        if (appointment != null && meetingAccessService.isAuthenticatedOwnerOrAdmin(appointment)) {
            return true;
        }
        return verifyPatientPrescriptionToken(token, appointmentId);
    }

    private boolean matchesSignature(String key, String data, String suppliedSig) {
        String expectedSig = sign(key, data);
        return MessageDigest.isEqual(
                expectedSig.getBytes(StandardCharsets.UTF_8),
                suppliedSig.getBytes(StandardCharsets.UTF_8));
    }

    private boolean hasStrongKey(String key) {
        return key != null && key.getBytes(StandardCharsets.UTF_8).length >= AuthTokenService.MIN_SECRET_BYTES;
    }

    private String sign(String key, String data) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(key.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            return Base64.getUrlEncoder().withoutPadding()
                    .encodeToString(mac.doFinal(data.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception ex) {
            throw new IllegalStateException("Failed to sign prescription access token.", ex);
        }
    }
}
