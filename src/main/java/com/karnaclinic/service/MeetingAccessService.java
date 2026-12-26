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
import com.karnaclinic.entity.MeetingStatus;
import com.karnaclinic.security.AuthTokenService;

/**
 * Enforces URL validation and fail-closed access control for Google Meet links.
 *
 * <p><b>Purpose-specific secret separation &amp; key hardening (P25-MED-04, P26BR-MED-01):</b></p>
 * <ul>
 *   <li>Signing key must be at least {@value AuthTokenService#MIN_SECRET_BYTES} UTF-8 bytes
 *       (fails closed otherwise).</li>
 *   <li>{@code MEETING_TOKEN_SECRET_PREVIOUS} and {@code LEGACY_CAPABILITY_TOKEN_SECRET} are
 *       strictly <b>verify-only</b> (never mint new tokens).</li>
 *   <li>Set {@code capability.tokens.legacy-enabled=false} (env var
 *       {@code CAPABILITY_TOKENS_LEGACY_ENABLED=false}) to retire legacy verification once
 *       the approved migration window closes.</li>
 * </ul>
 */
@Service
public class MeetingAccessService {

    private static final String GOOGLE_MEET_PREFIX = "https://meet.google.com/";
    private static final long DEFAULT_TOKEN_TTL_SECONDS = 7L * 24L * 3600L; // 7 days

    private final String tokenSecret;
    private final String previousSecret;
    private final String legacyVerifySecret;
    private final boolean legacyEnabled;

    @Autowired
    public MeetingAccessService(
            @Value("${MEETING_TOKEN_SECRET:${AUTH_TOKEN_SECRET:}}") String tokenSecret,
            @Value("${MEETING_TOKEN_SECRET_PREVIOUS:}") String previousSecret,
            @Value("${LEGACY_CAPABILITY_TOKEN_SECRET:}") String legacyVerifySecret,
            @Value("${capability.tokens.legacy-enabled:true}") boolean legacyEnabled) {
        this.tokenSecret = tokenSecret;
        this.previousSecret = previousSecret;
        this.legacyVerifySecret = legacyVerifySecret;
        this.legacyEnabled = legacyEnabled;
    }

    /** Backwards-compatible constructor used by existing unit tests. */
    public MeetingAccessService(String authTokenSecret) {
        this(authTokenSecret, "", "", true);
    }

    /** Constructor used by rotation tests controlling {@code legacyEnabled}. */
    public MeetingAccessService(String tokenSecret, String previousSecret, String legacyVerifySecret) {
        this(tokenSecret, previousSecret, legacyVerifySecret, true);
    }

    /**
     * Validates that a URL is a genuine Google Meet HTTPS link — rejects Jitsi links,
     * {@code http://}, {@code javascript:}, blank values, and arbitrary external hosts.
     */
    public boolean isValidGoogleMeetUrl(String url) {
        if (url == null || url.isBlank()) {
            return false;
        }
        String trimmed = url.trim();
        return trimmed.startsWith(GOOGLE_MEET_PREFIX)
                && trimmed.length() > GOOGLE_MEET_PREFIX.length()
                && !trimmed.contains(" ")
                && !trimmed.contains("\n")
                && !trimmed.contains("\r");
    }

    /** Returns true only when status is {@code READY} and URL passes {@link #isValidGoogleMeetUrl}. */
    public boolean hasJoinableMeeting(Appointment appointment) {
        return appointment != null
                && MeetingStatus.READY.equalsIgnoreCase(appointment.getMeetingStatus())
                && isValidGoogleMeetUrl(appointment.getMeetingLink());
    }

    /**
     * Mints an HMAC-SHA256 capability token scoped to {@code appointmentId} and {@code role}.
     * Fails closed (returns {@code null}) when secret is unset or shorter than 32 bytes.
     */
    public String generateToken(String appointmentId, String role) {
        if (!hasStrongKey(tokenSecret) || appointmentId == null || appointmentId.isBlank()) {
            return null;
        }
        long expiresAt = Instant.now().getEpochSecond() + DEFAULT_TOKEN_TTL_SECONDS;
        String safeRole = (role == null || role.isBlank()) ? "PATIENT" : role.toUpperCase();
        String payload = appointmentId + "|" + safeRole + "|" + expiresAt;
        String encodedPayload = Base64.getUrlEncoder().withoutPadding()
                .encodeToString(payload.getBytes(StandardCharsets.UTF_8));
        String signature = sign(tokenSecret, encodedPayload);
        return encodedPayload + "." + signature;
    }

    /** Verifies whether the current caller may view/join the consultation link for {@code appointment}. */
    public boolean isAuthorized(Appointment appointment, String token) {
        if (appointment == null) {
            return false;
        }
        if (isAuthenticatedOwnerOrAdmin(appointment)) {
            return true;
        }
        return verifyToken(token, appointment.getAppointmentId());
    }

    /** Verifies signature (current, previous, or enabled legacy verify-only), expiry, and binding. */
    public boolean verifyToken(String token, String expectedAppointmentId) {
        if (!hasStrongKey(tokenSecret)
                || token == null || token.isBlank()
                || expectedAppointmentId == null || expectedAppointmentId.isBlank()) {
            return false;
        }
        // Use limit -1 so trailing dots or empty components are rejected strictly.
        String[] parts = token.trim().split("\\.", -1);
        if (parts.length != 2 || parts[0].isBlank() || parts[1].isBlank()) {
            return false;
        }
        boolean sigValid = matchesSignature(tokenSecret, parts[0], parts[1])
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
                    || fields[0].isBlank()
                    || fields[1].isBlank()
                    || fields[2].isBlank()) {
                return false;
            }
            String tokenAppointmentId = fields[0];
            long expiresAt = Long.parseLong(fields[2]);
            return expectedAppointmentId.equals(tokenAppointmentId)
                    && Instant.now().getEpochSecond() <= expiresAt;
        } catch (Exception ex) {
            return false;
        }
    }

    /** Checks whether the current security principal holds {@code ROLE_ADMIN}. */
    public boolean isAuthenticatedAdmin() {
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        return auth != null
                && auth.isAuthenticated()
                && !"anonymousUser".equals(auth.getPrincipal())
                && auth.getAuthorities().stream().anyMatch(a -> "ROLE_ADMIN".equals(a.getAuthority()));
    }

    /** Checks whether the caller is an admin or the owning doctor for {@code doctorId}. */
    public boolean canAccessDoctor(Long doctorId) {
        if (isAuthenticatedAdmin()) {
            return true;
        }
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        if (auth == null || !auth.isAuthenticated()
                || "anonymousUser".equals(auth.getPrincipal())
                || doctorId == null) {
            return false;
        }
        boolean isDoctor = auth.getAuthorities().stream()
                .anyMatch(a -> "ROLE_DOCTOR".equals(a.getAuthority()));
        return isDoctor && String.valueOf(doctorId).equals(auth.getName());
    }

    /** Checks whether the caller is an admin or the owning doctor for {@code appointment}. */
    public boolean isAuthenticatedOwnerOrAdmin(Appointment appointment) {
        return appointment != null && canAccessDoctor(appointment.getDoctorId());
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
            byte[] hash = mac.doFinal(data.getBytes(StandardCharsets.UTF_8));
            return Base64.getUrlEncoder().withoutPadding().encodeToString(hash);
        } catch (Exception ex) {
            throw new IllegalStateException("Failed to sign meeting access token.", ex);
        }
    }
}
