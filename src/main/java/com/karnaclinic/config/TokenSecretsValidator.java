package com.karnaclinic.config;

import java.net.InetAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.InitializingBean;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Lazy;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;

import com.karnaclinic.security.AuthTokenService;

/**
 * Validates all required cryptographic token, encryption, and webhook secrets at
 * application startup without ever logging or exposing secret values (P26BR-HIGH-01).
 *
 * <p>Activated automatically whenever {@code token.secrets.strict-validation=true}
 * (env var: {@code TOKEN_SECRETS_STRICT_VALIDATION=true}) or active Spring profile
 * includes {@code staging}, {@code prod}, or {@code production}. Annotated with
 * {@link Lazy @Lazy(false)} so Spring Boot executes {@link #afterPropertiesSet()} eagerly
 * at startup even when {@code spring.main.lazy-initialization=true} is enabled
 * (P26BR-HIGH-01, Phase 2.7.4).</p>
 */
@Component
@Lazy(false)
public class TokenSecretsValidator implements InitializingBean {

    private static final Logger log = LoggerFactory.getLogger(TokenSecretsValidator.class);
    private static final int MIN_WEBHOOK_SECRET_BYTES = 16;
    private static final int AES_256_KEY_BYTES = 32;

    private final Environment environment;
    private final boolean strictValidation;
    private final String authTokenSecret;
    private final String oauthStateSecret;
    private final String meetingTokenSecret;
    private final String prescriptionTokenSecret;
    private final String reportTokenSecret;
    private final String whatsappAppSecret;
    private final String whatsappVerifyToken;
    private final String razorpayWebhookSecret;
    private final String googleTokenEncryptionKey;
    private final String authTokenSecretPrevious;
    private final String meetingTokenSecretPrevious;
    private final String prescriptionTokenSecretPrevious;
    private final String reportTokenSecretPrevious;
    private final String legacyCapabilityTokenSecret;
    private final String googleClientId;
    private final String googleClientSecret;
    private final String googleRedirectUri;
    private final String supabaseUrl;
    private final String supabaseServiceRoleKey;

    @Autowired
    public TokenSecretsValidator(
            Environment environment,
            @Value("${token.secrets.strict-validation:false}") boolean strictValidation,
            @Value("${AUTH_TOKEN_SECRET:}") String authTokenSecret,
            @Value("${GOOGLE_OAUTH_STATE_SECRET:}") String oauthStateSecret,
            @Value("${MEETING_TOKEN_SECRET:}") String meetingTokenSecret,
            @Value("${PRESCRIPTION_TOKEN_SECRET:}") String prescriptionTokenSecret,
            @Value("${REPORT_TOKEN_SECRET:}") String reportTokenSecret,
            @Value("${WHATSAPP_APP_SECRET:}") String whatsappAppSecret,
            @Value("${whatsapp.webhook.verify.token:}") String whatsappVerifyToken,
            @Value("${razorpay.webhook.secret:}") String razorpayWebhookSecret,
            @Value("${GOOGLE_TOKEN_ENCRYPTION_KEY:}") String googleTokenEncryptionKey,
            @Value("${AUTH_TOKEN_SECRET_PREVIOUS:}") String authTokenSecretPrevious,
            @Value("${MEETING_TOKEN_SECRET_PREVIOUS:}") String meetingTokenSecretPrevious,
            @Value("${PRESCRIPTION_TOKEN_SECRET_PREVIOUS:}") String prescriptionTokenSecretPrevious,
            @Value("${REPORT_TOKEN_SECRET_PREVIOUS:}") String reportTokenSecretPrevious,
            @Value("${LEGACY_CAPABILITY_TOKEN_SECRET:}") String legacyCapabilityTokenSecret,
            @Value("${google.client.id:${GOOGLE_CLIENT_ID:}}") String googleClientId,
            @Value("${google.client.secret:${GOOGLE_CLIENT_SECRET:}}") String googleClientSecret,
            @Value("${google.redirect.uri:${GOOGLE_REDIRECT_URI:}}") String googleRedirectUri,
            @Value("${supabase.url:${SUPABASE_URL:}}") String supabaseUrl,
            @Value("${supabase.service-role-key:${SUPABASE_SERVICE_ROLE_KEY:}}") String supabaseServiceRoleKey) {
        this.environment = environment;
        this.strictValidation = strictValidation;
        this.authTokenSecret = authTokenSecret;
        this.oauthStateSecret = oauthStateSecret;
        this.meetingTokenSecret = meetingTokenSecret;
        this.prescriptionTokenSecret = prescriptionTokenSecret;
        this.reportTokenSecret = reportTokenSecret;
        this.whatsappAppSecret = whatsappAppSecret;
        this.whatsappVerifyToken = whatsappVerifyToken;
        this.razorpayWebhookSecret = razorpayWebhookSecret;
        this.googleTokenEncryptionKey = googleTokenEncryptionKey;
        this.authTokenSecretPrevious = authTokenSecretPrevious;
        this.meetingTokenSecretPrevious = meetingTokenSecretPrevious;
        this.prescriptionTokenSecretPrevious = prescriptionTokenSecretPrevious;
        this.reportTokenSecretPrevious = reportTokenSecretPrevious;
        this.legacyCapabilityTokenSecret = legacyCapabilityTokenSecret;
        this.googleClientId = googleClientId;
        this.googleClientSecret = googleClientSecret;
        this.googleRedirectUri = googleRedirectUri;
        this.supabaseUrl = supabaseUrl;
        this.supabaseServiceRoleKey = supabaseServiceRoleKey;
    }

    /** Backwards-compatible 14-arg constructor used by existing unit tests. */
    public TokenSecretsValidator(
            Environment environment,
            boolean strictValidation,
            String authTokenSecret,
            String oauthStateSecret,
            String meetingTokenSecret,
            String prescriptionTokenSecret,
            String whatsappAppSecret,
            String whatsappVerifyToken,
            String razorpayWebhookSecret,
            String googleTokenEncryptionKey,
            String authTokenSecretPrevious,
            String meetingTokenSecretPrevious,
            String prescriptionTokenSecretPrevious,
            String legacyCapabilityTokenSecret) {
        this(
                environment,
                strictValidation,
                authTokenSecret,
                oauthStateSecret,
                meetingTokenSecret,
                prescriptionTokenSecret,
                "unit-test-report-token-secret-32-bytes-min!",
                whatsappAppSecret,
                whatsappVerifyToken,
                razorpayWebhookSecret,
                googleTokenEncryptionKey,
                authTokenSecretPrevious,
                meetingTokenSecretPrevious,
                prescriptionTokenSecretPrevious,
                "",
                legacyCapabilityTokenSecret,
                "unit-test-google-client-id.apps.googleusercontent.com",
                "unit-test-google-client-secret-placeholder",
                "https://staging.example.test/oauth2/callback/google",
                "https://staging-project.supabase.co",
                "unit-test-supabase-service-role-placeholder");
    }

    /** Backwards-compatible constructor used by existing unit tests. */
    public TokenSecretsValidator(
            Environment environment,
            boolean strictValidation,
            String authTokenSecret,
            String oauthStateSecret,
            String meetingTokenSecret,
            String prescriptionTokenSecret,
            String whatsappAppSecret) {
        this(
                environment,
                strictValidation,
                authTokenSecret,
                oauthStateSecret,
                meetingTokenSecret,
                prescriptionTokenSecret,
                "unit-test-report-token-secret-32-bytes-min!",
                whatsappAppSecret,
                "unit-test-verify-token-placeholder",
                "unit-test-rzp-webhook-secret",
                Base64.getEncoder().encodeToString(new byte[AES_256_KEY_BYTES]),
                "",
                "",
                "",
                "",
                "",
                "unit-test-google-client-id.apps.googleusercontent.com",
                "unit-test-google-client-secret-placeholder",
                "https://staging.example.test/oauth2/callback/google",
                "https://staging-project.supabase.co",
                "unit-test-supabase-service-role-placeholder");
    }

    @Override
    public void afterPropertiesSet() {
        boolean enforceStrict = strictValidation || isStrictProfileActive();

        Map<String, String> tokenSecrets = new LinkedHashMap<>();
        tokenSecrets.put("AUTH_TOKEN_SECRET", authTokenSecret);
        tokenSecrets.put("GOOGLE_OAUTH_STATE_SECRET", oauthStateSecret);
        tokenSecrets.put("MEETING_TOKEN_SECRET", meetingTokenSecret);
        tokenSecrets.put("PRESCRIPTION_TOKEN_SECRET", prescriptionTokenSecret);
        tokenSecrets.put("REPORT_TOKEN_SECRET", reportTokenSecret);

        Set<String> distinctDomainValues = new HashSet<>();
        for (Map.Entry<String, String> entry : tokenSecrets.entrySet()) {
            String name = entry.getKey();
            String value = entry.getValue();
            if (isBlank(value)) {
                handleViolation(enforceStrict, name + " is not configured.");
                continue;
            }
            if (utf8Length(value) < AuthTokenService.MIN_SECRET_BYTES) {
                handleViolation(
                        enforceStrict,
                        name + " must be at least " + AuthTokenService.MIN_SECRET_BYTES + " UTF-8 bytes.");
            }
            if (!distinctDomainValues.add(value)) {
                handleViolation(enforceStrict, name + " must be distinct from other security-domain secrets.");
            }
        }

        // Validate webhook secrets and verify-token separation (never reuse verify token as App Secret).
        validateNonBlankMinLength(enforceStrict, "WHATSAPP_APP_SECRET", whatsappAppSecret, MIN_WEBHOOK_SECRET_BYTES);
        validateNonBlankMinLength(enforceStrict, "whatsapp.webhook.verify.token", whatsappVerifyToken, 8);
        validateNonBlankMinLength(enforceStrict, "razorpay.webhook.secret", razorpayWebhookSecret, MIN_WEBHOOK_SECRET_BYTES);

        if (!isBlank(whatsappAppSecret) && !isBlank(whatsappVerifyToken)
                && whatsappAppSecret.equals(whatsappVerifyToken)) {
            handleViolation(enforceStrict, "WHATSAPP_APP_SECRET must be distinct from whatsapp.webhook.verify.token.");
        }
        if (!isBlank(whatsappVerifyToken) && !distinctDomainValues.add(whatsappVerifyToken)) {
            handleViolation(enforceStrict, "whatsapp.webhook.verify.token must be distinct from other security-domain secrets.");
        }
        if (!isBlank(whatsappAppSecret) && !distinctDomainValues.add(whatsappAppSecret)) {
            handleViolation(enforceStrict, "WHATSAPP_APP_SECRET must be distinct from token signing secrets.");
        }
        if (!isBlank(razorpayWebhookSecret) && !distinctDomainValues.add(razorpayWebhookSecret)) {
            handleViolation(enforceStrict, "razorpay.webhook.secret must be distinct from token/app secrets.");
        }

        // Validate exact 32-byte Base64 AES-256-GCM encryption key.
        if (isBlank(googleTokenEncryptionKey)) {
            handleViolation(enforceStrict, "GOOGLE_TOKEN_ENCRYPTION_KEY is not configured.");
        } else {
            String trimmedAesKey = googleTokenEncryptionKey.trim();
            try {
                byte[] decoded = Base64.getDecoder().decode(trimmedAesKey);
                if (decoded.length != AES_256_KEY_BYTES) {
                    handleViolation(
                            enforceStrict,
                            "GOOGLE_TOKEN_ENCRYPTION_KEY must decode to exactly 32 bytes (256 bits).");
                }
            } catch (IllegalArgumentException ex) {
                handleViolation(
                        enforceStrict,
                        "GOOGLE_TOKEN_ENCRYPTION_KEY must be valid Base64 encoding exactly 32 bytes.");
            }
            if (!distinctDomainValues.add(trimmedAesKey)) {
                handleViolation(
                        enforceStrict,
                        "GOOGLE_TOKEN_ENCRYPTION_KEY must be distinct from other security-domain secrets.");
            }
        }

        // Validate mandatory Google OAuth and Supabase Storage config (Phase 2.7.4 / 2.7.5).
        if (isBlank(googleClientId) || "CLIENT_ID".equalsIgnoreCase(googleClientId.trim())) {
            handleViolation(enforceStrict, "GOOGLE_CLIENT_ID is not configured or still uses a placeholder.");
        }
        if (isBlank(googleClientSecret) || "CLIENT_SECRET".equalsIgnoreCase(googleClientSecret.trim())) {
            handleViolation(enforceStrict, "GOOGLE_CLIENT_SECRET is not configured or still uses a placeholder.");
        }
        if (isBlank(googleRedirectUri)) {
            handleViolation(enforceStrict, "GOOGLE_REDIRECT_URI is not configured.");
        } else if (enforceStrict && !isValidStrictGoogleRedirectUri(googleRedirectUri.trim())) {
            handleViolation(
                    enforceStrict,
                    "GOOGLE_REDIRECT_URI must be a valid non-localhost https:// URI without user information or fragments.");
        }
        if (isBlank(supabaseUrl)) {
            handleViolation(enforceStrict, "SUPABASE_URL is not configured.");
        } else if (!isValidSupabaseUrl(supabaseUrl.trim())) {
            handleViolation(
                    enforceStrict,
                    "SUPABASE_URL must be a valid https:// origin URL without user information, path, query, or fragment.");
        }
        if (isBlank(supabaseServiceRoleKey)) {
            handleViolation(enforceStrict, "SUPABASE_SERVICE_ROLE_KEY is not configured.");
        }

        // Validate optional rotation/legacy grace keys whenever supplied.
        validateOptionalKey(enforceStrict, "AUTH_TOKEN_SECRET_PREVIOUS", authTokenSecretPrevious, authTokenSecret, "AUTH_TOKEN_SECRET");
        validateOptionalKey(enforceStrict, "MEETING_TOKEN_SECRET_PREVIOUS", meetingTokenSecretPrevious, meetingTokenSecret, "MEETING_TOKEN_SECRET");
        validateOptionalKey(enforceStrict, "PRESCRIPTION_TOKEN_SECRET_PREVIOUS", prescriptionTokenSecretPrevious, prescriptionTokenSecret, "PRESCRIPTION_TOKEN_SECRET");
        validateOptionalKey(enforceStrict, "REPORT_TOKEN_SECRET_PREVIOUS", reportTokenSecretPrevious, reportTokenSecret, "REPORT_TOKEN_SECRET");
        validateOptionalKey(enforceStrict, "LEGACY_CAPABILITY_TOKEN_SECRET", legacyCapabilityTokenSecret, null, null);
    }

    private void validateNonBlankMinLength(boolean enforceStrict, String name, String value, int minBytes) {
        if (isBlank(value)) {
            handleViolation(enforceStrict, name + " is not configured.");
        } else if (utf8Length(value) < minBytes) {
            handleViolation(enforceStrict, name + " must be at least " + minBytes + " UTF-8 bytes.");
        }
    }

    private void validateOptionalKey(
            boolean enforceStrict,
            String name,
            String value,
            String currentValue,
            String currentName) {
        if (isBlank(value)) {
            return;
        }
        if (utf8Length(value) < AuthTokenService.MIN_SECRET_BYTES) {
            handleViolation(
                    enforceStrict,
                    name + " must be at least " + AuthTokenService.MIN_SECRET_BYTES + " UTF-8 bytes when configured.");
        }
        if (currentValue != null && !isBlank(currentValue) && value.equals(currentValue)) {
            handleViolation(
                    enforceStrict,
                    name + " must be distinct from " + currentName + " when configured.");
        }
    }

    private boolean isValidStrictGoogleRedirectUri(String raw) {
        if (raw.chars().anyMatch(Character::isWhitespace)) {
            return false;
        }
        final URI uri;
        try {
            uri = URI.create(raw);
        } catch (IllegalArgumentException ex) {
            return false;
        }
        if (!"https".equalsIgnoreCase(uri.getScheme())) {
            return false;
        }
        String host = uri.getHost();
        if (host == null || host.isBlank() || uri.getRawUserInfo() != null || uri.getRawFragment() != null) {
            return false;
        }
        int port = uri.getPort();
        if (port != -1 && (port < 1 || port > 65535)) {
            return false;
        }
        if (hasInvalidAuthorityPort(uri.getRawAuthority())) {
            return false;
        }
        return !isLoopbackOrUnspecifiedHost(host);
    }

    private boolean isValidSupabaseUrl(String raw) {
        if (raw.chars().anyMatch(Character::isWhitespace)) {
            return false;
        }
        final URI uri;
        try {
            uri = URI.create(raw);
        } catch (IllegalArgumentException ex) {
            return false;
        }
        if (!"https".equalsIgnoreCase(uri.getScheme())) {
            return false;
        }
        String host = uri.getHost();
        if (host == null || host.isBlank() || uri.getRawUserInfo() != null) {
            return false;
        }
        if (uri.getRawPath() != null && !uri.getRawPath().isEmpty()) {
            return false;
        }
        if (uri.getRawQuery() != null || uri.getRawFragment() != null) {
            return false;
        }
        int port = uri.getPort();
        if (port != -1 && (port < 1 || port > 65535)) {
            return false;
        }
        return !hasInvalidAuthorityPort(uri.getRawAuthority());
    }

    private boolean hasInvalidAuthorityPort(String authority) {
        if (authority == null || authority.isEmpty() || authority.endsWith("]")) {
            return false;
        }
        int colonIdx = authority.lastIndexOf(':');
        if (colonIdx > -1) {
            String portPart = authority.substring(colonIdx + 1);
            return portPart.isEmpty() || !portPart.matches("[0-9]+");
        }
        return false;
    }

    private boolean isLoopbackOrUnspecifiedHost(String rawHost) {
        String host = rawHost.trim().toLowerCase(Locale.ENGLISH);
        if (host.startsWith("[") && host.endsWith("]")) {
            host = host.substring(1, host.length() - 1);
        }
        // Strip trailing DNS root dot(s) so "localhost." and "127.0.0.1." normalize accurately.
        while (host.endsWith(".")) {
            host = host.substring(0, host.length() - 1);
        }
        if (host.isEmpty()) {
            return true;
        }
        // RFC 6761 reserved loopback names (never falsely rejects "not-localhost.example.com").
        if ("localhost".equals(host) || host.endsWith(".localhost")) {
            return true;
        }
        // IPv6 numeric literals only (never DNS-resolves arbitrary public hostnames).
        if (host.contains(":")) {
            if (!host.matches("^[0-9a-f:.]+$")) {
                return true;
            }
            try {
                InetAddress addr = InetAddress.getByName(host);
                return addr.isLoopbackAddress() || addr.isAnyLocalAddress();
            } catch (Exception ex) {
                return true;
            }
        }
        // Standard, shorthand, octal, integer, and hex IPv4 literals (e.g. 127.1, 2130706433, 0x7f000001).
        Long ipv4 = tryParseIpv4Literal(host);
        if (ipv4 != null) {
            long firstOctet = (ipv4 >>> 24) & 0xffL;
            return ipv4 == 0L || firstOctet == 0L || firstOctet == 127L;
        }
        return false;
    }

    /**
     * Parses RFC/inet_aton IPv4 literals without performing any DNS lookup.
     * Returns {@code null} for regular domain names (including hostnames containing "localhost").
     */
    private Long tryParseIpv4Literal(String host) {
        String[] parts = host.split("\\.", -1);
        if (parts.length < 1 || parts.length > 4) {
            return null;
        }
        long[] values = new long[parts.length];
        for (int i = 0; i < parts.length; i++) {
            String p = parts[i];
            if (p.isEmpty()) {
                return null;
            }
            try {
                if (p.startsWith("0x")) {
                    if (p.length() == 2 || !p.substring(2).matches("[0-9a-f]+")) {
                        return null;
                    }
                    values[i] = Long.parseLong(p.substring(2), 16);
                } else if (p.startsWith("0") && p.length() > 1) {
                    if (!p.matches("[0-7]+")) {
                        return null;
                    }
                    values[i] = Long.parseLong(p, 8);
                } else if (p.matches("[0-9]+")) {
                    values[i] = Long.parseLong(p, 10);
                } else {
                    return null;
                }
            } catch (NumberFormatException ex) {
                return null;
            }
        }
        return switch (parts.length) {
            case 1 -> values[0] <= 0xffffffffL ? values[0] : null;
            case 2 -> (values[0] <= 0xffL && values[1] <= 0xffffffL)
                    ? ((values[0] << 24) | values[1]) : null;
            case 3 -> (values[0] <= 0xffL && values[1] <= 0xffL && values[2] <= 0xffffL)
                    ? ((values[0] << 24) | (values[1] << 16) | values[2]) : null;
            case 4 -> (values[0] <= 0xffL && values[1] <= 0xffL && values[2] <= 0xffL && values[3] <= 0xffL)
                    ? ((values[0] << 24) | (values[1] << 16) | (values[2] << 8) | values[3]) : null;
            default -> null;
        };
    }

    private boolean isStrictProfileActive() {
        if (environment == null) {
            return false;
        }
        for (String profile : environment.getActiveProfiles()) {
            if ("prod".equalsIgnoreCase(profile)
                    || "production".equalsIgnoreCase(profile)
                    || "staging".equalsIgnoreCase(profile)) {
                return true;
            }
        }
        return false;
    }

    private boolean isBlank(String value) {
        return value == null || value.isBlank();
    }

    private int utf8Length(String value) {
        return value.getBytes(StandardCharsets.UTF_8).length;
    }

    private void handleViolation(boolean enforceStrict, String message) {
        if (enforceStrict) {
            throw new IllegalStateException("Security configuration error: " + message);
        }
        log.warn("Security configuration warning (non-strict mode): {}", message);
    }
}
