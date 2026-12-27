package com.karnaclinic.service;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Clock;
import java.time.Instant;
import java.util.Base64;
import java.util.Locale;
import java.util.Optional;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import com.karnaclinic.entity.Appointment;
import com.karnaclinic.security.AuthTokenService;

/**
 * Dedicated purpose-bound HMAC-SHA256 capability token service strictly for private
 * medical report access (P27R-HIGH-01, Phase 2.7.1).
 *
 * <p><b>Domain isolation guarantees (NO coupling with Google Meet tokens):</b></p>
 * <ul>
 *   <li>Requires its own {@code REPORT_TOKEN_SECRET} ({@code >= 32} UTF-8 bytes) with
 *       <b>zero</b> fallback to {@code MEETING_TOKEN_SECRET} or {@code AUTH_TOKEN_SECRET}.</li>
 *   <li>Optional {@code REPORT_TOKEN_SECRET_PREVIOUS} is strictly verify-only for
 *       zero-downtime key rotation.</li>
 *   <li>Token payload binds explicit purpose ({@code RPT}), appointment ID, irreversible
 *       HMAC fingerprint of the patient's server-stored contact identity
 *       ({@code email}, {@code phone}), explicit role ({@code PATIENT}), and 24-hour TTL:
 *       {@code base64url("RPT|<appointmentId>|<patientFp>|PATIENT|<expiresAt>").base64url(hmacSha256)}.</li>
 *   <li>Strict delimiter parsing ({@code split(..., -1)}) rejects trailing dots/pipes,
 *       blank/extra fields, wrong purpose, wrong role, wrong appointment, mismatched
 *       patient identity, invalid signatures, and expired tokens.</li>
 * </ul>
 *
 * <p><b>Revocation &amp; rotation notes:</b> Stateless tokens cannot be individually
 * revoked without a server-side denylist; mitigation relies on the 24-hour TTL,
 * patient contact-identity binding (updating email/phone invalidates old tokens), and
 * rotating {@code REPORT_TOKEN_SECRET} (keeping {@code REPORT_TOKEN_SECRET_PREVIOUS}
 * verify-only during the 24-hour grace window).</p>
 */
@Service
public class ReportAccessService {

    public static final String PURPOSE = "RPT";
    public static final String REQUIRED_ROLE = "PATIENT";
    public static final long DEFAULT_TOKEN_TTL_SECONDS = 24L * 3600L; // 24 hours
    public static final int MIN_SECRET_BYTES = AuthTokenService.MIN_SECRET_BYTES; // 32 bytes

    private final String secret;
    private final String previousSecret;
    private final Clock clock;

    @Autowired
    public ReportAccessService(
            @Value("${REPORT_TOKEN_SECRET:}") String secret,
            @Value("${REPORT_TOKEN_SECRET_PREVIOUS:}") String previousSecret) {
        this(secret, previousSecret, Clock.systemUTC());
    }

    /** Constructor for isolated unit tests controlling keys and deterministic clock. */
    public ReportAccessService(String secret, String previousSecret, Clock clock) {
        this.secret = secret != null ? secret : "";
        this.previousSecret = previousSecret != null ? previousSecret : "";
        this.clock = clock != null ? clock : Clock.systemUTC();
    }

    public ReportAccessService(String secret) {
        this(secret, "", Clock.systemUTC());
    }

    /**
     * Mints a dedicated 24-hour {@code RPT} capability token bound to {@code appointment}'s
     * reference ID and server-stored patient contact identity. Fails closed ({@code null})
     * when {@code REPORT_TOKEN_SECRET} is missing or shorter than 32 bytes.
     */
    public String generatePatientReportToken(Appointment appointment) {
        if (!hasStrongKey(secret)
                || appointment == null
                || appointment.getAppointmentId() == null
                || appointment.getAppointmentId().isBlank()) {
            return null;
        }
        String appointmentRef = appointment.getAppointmentId().trim();
        if (appointmentRef.contains("|")) {
            return null;
        }
        String patientFingerprint = computePatientFingerprint(secret, appointment);
        long expiresAt = clock.instant().getEpochSecond() + DEFAULT_TOKEN_TTL_SECONDS;
        String payload = PURPOSE + "|" + appointmentRef + "|" + patientFingerprint
                + "|" + REQUIRED_ROLE + "|" + expiresAt;
        String encoded = Base64.getUrlEncoder().withoutPadding()
                .encodeToString(payload.getBytes(StandardCharsets.UTF_8));
        return encoded + "." + sign(secret, encoded);
    }

    /**
     * Strictly verifies a patient {@code X-Report-Token} against the target
     * {@code appointment}'s ID and current server-stored patient contact identity.
     * Supports verify-only {@code REPORT_TOKEN_SECRET_PREVIOUS} during rotation.
     */
    public boolean verifyPatientReportToken(String token, Appointment appointment) {
        if (!hasStrongKey(secret)
                || token == null || token.isBlank()
                || appointment == null
                || appointment.getAppointmentId() == null
                || appointment.getAppointmentId().isBlank()) {
            return false;
        }
        String[] parts = token.trim().split("\\.", -1);
        if (parts.length != 2 || parts[0].isBlank() || parts[1].isBlank()) {
            return false;
        }

        String matchedKey = null;
        if (matchesSignature(secret, parts[0], parts[1])) {
            matchedKey = secret;
        } else if (hasStrongKey(previousSecret) && matchesSignature(previousSecret, parts[0], parts[1])) {
            matchedKey = previousSecret;
        }
        if (matchedKey == null) {
            return false;
        }

        try {
            String decoded = new String(
                    Base64.getUrlDecoder().decode(parts[0]),
                    StandardCharsets.UTF_8);
            String[] fields = decoded.split("\\|", -1);
            if (fields.length != 5
                    || !PURPOSE.equals(fields[0])
                    || fields[1].isBlank()
                    || fields[2].isBlank()
                    || !REQUIRED_ROLE.equals(fields[3])
                    || fields[4].isBlank()) {
                return false;
            }
            String tokenAppointmentId = fields[1];
            String tokenPatientFp = fields[2];
            long expiresAt = Long.parseLong(fields[4]);

            if (!appointment.getAppointmentId().trim().equals(tokenAppointmentId)) {
                return false;
            }
            if (clock.instant().getEpochSecond() > expiresAt) {
                return false;
            }
            String expectedFp = computePatientFingerprint(matchedKey, appointment);
            return MessageDigest.isEqual(
                    expectedFp.getBytes(StandardCharsets.UTF_8),
                    tokenPatientFp.getBytes(StandardCharsets.UTF_8));
        } catch (Exception ex) {
            return false;
        }
    }

    /** Optional inspection helper used only by tests verifying secret strength. */
    public boolean isConfigured() {
        return hasStrongKey(secret);
    }

    private String computePatientFingerprint(String key, Appointment appointment) {
        String email = Optional.ofNullable(appointment.getEmail())
                .map(s -> s.trim().toLowerCase(Locale.ENGLISH).replace("|", ""))
                .orElse("");
        String phone = Optional.ofNullable(appointment.getPhone())
                .map(s -> s.replaceAll("[^0-9+]", ""))
                .orElse("");
        String canonical = "patient-fp|" + appointment.getAppointmentId().trim() + "|" + email + "|" + phone;
        return sign(key, canonical).substring(0, 24);
    }

    private boolean matchesSignature(String key, String data, String suppliedSig) {
        String expectedSig = sign(key, data);
        return MessageDigest.isEqual(
                expectedSig.getBytes(StandardCharsets.UTF_8),
                suppliedSig.getBytes(StandardCharsets.UTF_8));
    }

    private static boolean hasStrongKey(String key) {
        return key != null && key.getBytes(StandardCharsets.UTF_8).length >= MIN_SECRET_BYTES;
    }

    private String sign(String key, String data) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(key.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            return Base64.getUrlEncoder().withoutPadding()
                    .encodeToString(mac.doFinal(data.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception ex) {
            throw new IllegalStateException("Failed to sign report access token.");
        }
    }
}
