package com.karnaclinic.security;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.Base64;
import java.util.Optional;
import java.util.UUID;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

/**
 * Issues and verifies stateless custom HMAC-SHA256 Bearer tokens for clinic admins and
 * doctors.
 *
 * <p><b>Format note (NOT a standards-compliant JWT):</b> Uses a compact domain-bound
 * custom authenticated token format:
 * {@code base64url("v2|<iss>|<aud>|<jti>|<subject>|<role>|<expiresAt>").base64url(hmacSha256)}.
 * Signatures are compared in constant time ({@link MessageDigest#isEqual}), keys must be
 * at least {@value #MIN_SECRET_BYTES} UTF-8 bytes, and an optional
 * {@code AUTH_TOKEN_SECRET_PREVIOUS} supports zero-downtime key rotation (verify-only).</p>
 */
@Service
public class AuthTokenService {

    public static final String EXPECTED_ISSUER = "karna-clinic-api";
    public static final String EXPECTED_AUDIENCE = "karna-clinic-portal";
    public static final int MIN_SECRET_BYTES = 32;

    private static final long TOKEN_TTL_SECONDS = 8L * 3600L; // 8 hours
    private static final String VERSION = "v2";

    private final String secret;
    private final String previousSecret;

    @Autowired
    public AuthTokenService(
            @Value("${AUTH_TOKEN_SECRET:}") String secret,
            @Value("${AUTH_TOKEN_SECRET_PREVIOUS:}") String previousSecret) {
        this.secret = secret;
        this.previousSecret = previousSecret;
    }

    /** Backwards-compatible single-secret constructor used by existing unit tests. */
    public AuthTokenService(String secret) {
        this(secret, "");
    }

    /** Verified identity and authenticated claims extracted from a valid {@code v2} Bearer token. */
    public record AuthPrincipal(
            String subject,
            String role,
            long expiresAtEpochSeconds,
            String issuer,
            String audience,
            String jti) {
    }

    /**
     * Mints a signed {@code v2} token binding {@code iss}, {@code aud}, unique {@code jti},
     * {@code subject} (numeric doctor ID or {@code admin:<username>}), uppercase {@code role}
     * ({@code DOCTOR} or {@code ADMIN}), and 8-hour expiry.
     */
    public String issueToken(String subject, String role) {
        if (!isValidSecret(secret)) {
            throw new IllegalStateException(
                    "AUTH_TOKEN_SECRET must be configured with at least " + MIN_SECRET_BYTES + " bytes.");
        }
        if (subject == null || subject.isBlank() || role == null || role.isBlank()) {
            throw new IllegalArgumentException("Token subject and role are required.");
        }
        String safeSubject = subject.trim().replace("|", "");
        String safeRole = role.trim().toUpperCase();
        if (safeSubject.isBlank() || (!"ADMIN".equals(safeRole) && !"DOCTOR".equals(safeRole))) {
            throw new IllegalArgumentException("Invalid token subject or role.");
        }
        long expiresAt = Instant.now().getEpochSecond() + TOKEN_TTL_SECONDS;
        String jti = UUID.randomUUID().toString();
        String payload = VERSION + "|" + EXPECTED_ISSUER + "|" + EXPECTED_AUDIENCE + "|"
                + jti + "|" + safeSubject + "|" + safeRole + "|" + expiresAt;
        String encodedPayload = Base64.getUrlEncoder().withoutPadding()
                .encodeToString(payload.getBytes(StandardCharsets.UTF_8));
        return encodedPayload + "." + sign(secret, encodedPayload);
    }

    /**
     * Verifies signature (current secret, then optional previous secret for rotation),
     * version, issuer, audience, non-blank {@code jti}, role, subject, and expiration.
     */
    public Optional<AuthPrincipal> verifyToken(String token) {
        if (!isValidSecret(secret) || token == null || token.isBlank()) {
            return Optional.empty();
        }
        // Use limit -1 so trailing delimiters (e.g., "payload.sig.") fail strictly.
        String[] parts = token.trim().split("\\.", -1);
        if (parts.length != 2 || parts[0].isBlank() || parts[1].isBlank()) {
            return Optional.empty();
        }
        boolean signatureValid = matchesSignature(secret, parts[0], parts[1])
                || (isValidSecret(previousSecret) && matchesSignature(previousSecret, parts[0], parts[1]));
        if (!signatureValid) {
            return Optional.empty();
        }
        try {
            String decoded = new String(
                    Base64.getUrlDecoder().decode(parts[0]),
                    StandardCharsets.UTF_8);
            // Reject trailing '|' or empty/extra fields strictly.
            String[] fields = decoded.split("\\|", -1);
            if (fields.length != 7 || !VERSION.equals(fields[0])) {
                return Optional.empty();
            }
            String issuer = fields[1];
            String audience = fields[2];
            String jti = fields[3];
            String subject = fields[4];
            String role = fields[5];
            long expiresAt = Long.parseLong(fields[6]);

            if (!EXPECTED_ISSUER.equals(issuer)
                    || !EXPECTED_AUDIENCE.equals(audience)
                    || jti.isBlank()
                    || subject.isBlank()
                    || (!"ADMIN".equals(role) && !"DOCTOR".equals(role))) {
                return Optional.empty();
            }
            if (Instant.now().getEpochSecond() > expiresAt) {
                return Optional.empty();
            }
            return Optional.of(new AuthPrincipal(subject, role, expiresAt, issuer, audience, jti));
        } catch (Exception ex) {
            return Optional.empty();
        }
    }

    /**
     * Computes a compact, irreversible HMAC-SHA256 credential fingerprint for legacy
     * {@code admin_settings} accounts so changing the admin username or password
     * immediately invalidates all previously issued {@code admin:} Bearer tokens across
     * all application instances — without exposing password hashes or requiring a DB
     * migration (P26BR-MED-01).
     */
    public String computeAdminCredentialStamp(String username, String passwordHash) {
        if (!isValidSecret(secret) || username == null || passwordHash == null) {
            throw new IllegalStateException("Cannot compute admin credential stamp.");
        }
        String safeUser = username.trim().replace("|", "").replace(":", "");
        String sig = sign(secret, "admin-cred|" + safeUser + "|" + passwordHash);
        return sig.substring(0, 16);
    }

    /** Formats a stamped {@code admin:<username>:<stamp>} subject for {@code ROLE_ADMIN} tokens. */
    public String buildAdminSubject(String username, String passwordHash) {
        String safeUser = username.trim().replace("|", "").replace(":", "");
        return "admin:" + safeUser + ":" + computeAdminCredentialStamp(safeUser, passwordHash);
    }

    /** Verifies a stamped {@code admin:<username>:<stamp>} subject against current DB credentials. */
    public boolean verifyAdminSubjectStamp(String subject, String currentUsername, String currentPasswordHash) {
        if (subject == null || currentUsername == null || currentPasswordHash == null) {
            return false;
        }
        // Use limit -1 so trailing colons (e.g., "admin:user:stamp:") are rejected strictly.
        String[] parts = subject.split(":", -1);
        if (parts.length != 3 || !"admin".equals(parts[0]) || parts[1].isBlank() || parts[2].isBlank()) {
            return false;
        }
        String safeUser = currentUsername.trim().replace("|", "").replace(":", "");
        if (!safeUser.equals(parts[1])) {
            return false;
        }
        // Accept current key stamp (and previous key stamp during zero-downtime rotation).
        String expectedCurrent = sign(secret, "admin-cred|" + safeUser + "|" + currentPasswordHash).substring(0, 16);
        boolean matches = MessageDigest.isEqual(
                expectedCurrent.getBytes(StandardCharsets.UTF_8),
                parts[2].getBytes(StandardCharsets.UTF_8));
        if (!matches && isValidSecret(previousSecret)) {
            String expectedPrev = sign(previousSecret, "admin-cred|" + safeUser + "|" + currentPasswordHash).substring(0, 16);
            matches = MessageDigest.isEqual(
                    expectedPrev.getBytes(StandardCharsets.UTF_8),
                    parts[2].getBytes(StandardCharsets.UTF_8));
        }
        return matches;
    }

    private boolean matchesSignature(String key, String data, String suppliedSig) {
        String expectedSig = sign(key, data);
        return MessageDigest.isEqual(
                expectedSig.getBytes(StandardCharsets.UTF_8),
                suppliedSig.getBytes(StandardCharsets.UTF_8));
    }

    private static boolean isValidSecret(String key) {
        return key != null && key.getBytes(StandardCharsets.UTF_8).length >= MIN_SECRET_BYTES;
    }

    private String sign(String key, String data) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(key.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            return Base64.getUrlEncoder().withoutPadding()
                    .encodeToString(mac.doFinal(data.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception ex) {
            throw new IllegalStateException("Failed to sign auth token.", ex);
        }
    }
}
