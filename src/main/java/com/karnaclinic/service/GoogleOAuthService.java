package com.karnaclinic.service;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.Base64;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Map;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.karnaclinic.entity.GoogleOAuthCredential;
import com.karnaclinic.entity.GoogleOAuthPendingState;
import com.karnaclinic.repository.GoogleOAuthCredentialRepository;
import com.karnaclinic.repository.GoogleOAuthPendingStateRepository;
import com.karnaclinic.service.GoogleCalendarGateway.AccessTokenResult;
import com.karnaclinic.service.GoogleCalendarGateway.GoogleApiException;
import com.karnaclinic.service.GoogleCalendarGateway.TokenExchangeResult;

/**
 * Manages the clinic's single Google OAuth 2.0 connection: consent URL generation with
 * durable single-use CSRF {@code state}, encrypted refresh-token persistence, and
 * thread-safe in-memory access-token caching with automatic refresh before expiry.
 *
 * <p><b>Why store only an encrypted refresh token?</b> Google access tokens expire in
 * ~1 hour and are kept strictly in RAM (never in the DB or API responses). Refresh tokens
 * are long-lived, so they are encrypted with AES-256-GCM before saving to
 * {@code google_oauth_credentials}. Pending OAuth CSRF nonce digests are stored durably in
 * {@code google_oauth_pending_states} (V13) and consumed atomically via conditional
 * {@code DELETE}, surviving restarts and multi-instance deployments (P3543-MED-04).</p>
 */
@Service
public class GoogleOAuthService {

    private static final long EXPIRY_BUFFER_SECONDS = 60L;
    private static final long STATE_TTL_SECONDS = 600L; // 10 minutes
    private static final String STATE_PURPOSE_CONNECT = "CONNECT";
    private static final String GOOGLE_AUTH_ENDPOINT = "https://accounts.google.com/o/oauth2/v2/auth";

    private final GoogleOAuthCredentialRepository credentialRepository;
    private final GoogleOAuthPendingStateRepository pendingStateRepository;
    private final GoogleCalendarGateway calendarGateway;
    private final GoogleTokenCryptoService cryptoService;
    private final String clientId;
    private final String redirectUri;
    private final String stateSecret;
    private final Clock clock;
    private final SecureRandom secureRandom = new SecureRandom();

    // Synchronized in-memory access-token cache (never persisted or exposed to React).
    private String cachedAccessToken;
    private Instant cachedExpiresAt = Instant.EPOCH;

    @Autowired
    public GoogleOAuthService(
            GoogleOAuthCredentialRepository credentialRepository,
            GoogleOAuthPendingStateRepository pendingStateRepository,
            GoogleCalendarGateway calendarGateway,
            GoogleTokenCryptoService cryptoService,
            @Value("${google.client.id:${GOOGLE_CLIENT_ID:}}") String clientId,
            @Value("${google.redirect.uri:${GOOGLE_REDIRECT_URI:http://localhost:8080/oauth2/callback/google}}") String redirectUri,
            @Value("${GOOGLE_OAUTH_STATE_SECRET:${AUTH_TOKEN_SECRET:}}") String stateSecret) {
        this(
                credentialRepository,
                pendingStateRepository,
                calendarGateway,
                cryptoService,
                clientId,
                redirectUri,
                stateSecret,
                Clock.systemUTC());
    }

    /** Constructor allowing deterministic clock control in automated tests. */
    public GoogleOAuthService(
            GoogleOAuthCredentialRepository credentialRepository,
            GoogleOAuthPendingStateRepository pendingStateRepository,
            GoogleCalendarGateway calendarGateway,
            GoogleTokenCryptoService cryptoService,
            String clientId,
            String redirectUri,
            String stateSecret,
            Clock clock) {
        this.credentialRepository = credentialRepository;
        this.pendingStateRepository = pendingStateRepository;
        this.calendarGateway = calendarGateway;
        this.cryptoService = cryptoService;
        this.clientId = clientId;
        this.redirectUri = redirectUri;
        this.stateSecret = stateSecret;
        this.clock = clock != null ? clock : Clock.systemUTC();
    }

    /**
     * Builds a Google OAuth 2.0 consent URL requesting offline access and minimal Calendar scope.
     * Binds the signed, single-use CSRF {@code state} strictly to the initiating authenticated
     * administrator principal and the {@code CONNECT} operation.
     */
    public String buildAuthorizationUrl(String adminPrincipal) {
        if (adminPrincipal == null || adminPrincipal.isBlank()) {
            throw new GoogleApiException(
                    "ADMIN_AUTH_REQUIRED",
                    "Authenticated administrator identity is required to initiate Google OAuth.",
                    false,
                    false,
                    null);
        }
        if (clientId == null || clientId.isBlank()) {
            throw new IllegalStateException("GOOGLE_CLIENT_ID is not configured.");
        }
        String state = generateSignedState(adminPrincipal.trim(), STATE_PURPOSE_CONNECT);
        return GOOGLE_AUTH_ENDPOINT
                + "?client_id=" + urlEncode(clientId)
                + "&redirect_uri=" + urlEncode(redirectUri)
                + "&response_type=code"
                + "&scope=" + urlEncode(GoogleCalendarApiGateway.CALENDAR_EVENTS_SCOPE)
                + "&access_type=offline"
                + "&prompt=consent"
                + "&include_granted_scopes=true"
                + "&state=" + urlEncode(state);
    }

    /**
     * Handles Google's OAuth redirect callback: atomically validates and consumes the
     * single-use, admin-bound CSRF {@code state}, exchanges the one-time code, encrypts
     * the refresh token, and saves the clinic credential record.
     *
     * <p>Because Google redirects directly to this endpoint without an SPA Bearer header,
     * the signed single-use {@code state} serves as the callback's authorization boundary —
     * guaranteeing an anonymous caller can never initiate or overwrite the clinic connection.</p>
     */
    @Transactional
    public void handleOAuthCallback(String code, String state) {
        verifyAndConsumeSignedState(state, STATE_PURPOSE_CONNECT);
        if (code == null || code.isBlank()) {
            throw new GoogleApiException("MISSING_AUTH_CODE", "Authorization code is missing.", false, false, null);
        }
        TokenExchangeResult tokens = calendarGateway.exchangeAuthorizationCode(code, redirectUri);
        if (tokens.refreshToken() == null || tokens.refreshToken().isBlank()) {
            throw new GoogleApiException("MISSING_REFRESH_TOKEN", "Google did not return an offline refresh token.", false, false, null);
        }

        String encryptedRefresh = cryptoService.encrypt(tokens.refreshToken());
        LocalDateTime now = nowUtc();

        GoogleOAuthCredential credential = GoogleOAuthCredential.builder()
                .id(GoogleOAuthCredential.CLINIC_CREDENTIAL_ID)
                .encryptedRefreshToken(encryptedRefresh)
                .scopes(tokens.scopes() != null ? tokens.scopes() : GoogleCalendarApiGateway.CALENDAR_EVENTS_SCOPE)
                .status(GoogleOAuthCredential.STATUS_CONNECTED)
                .connectedAt(now)
                .updatedAt(now)
                .lastError(null)
                .build();
        credentialRepository.save(credential);

        synchronized (this) {
            cachedAccessToken = tokens.accessToken();
            cachedExpiresAt = Instant.now().plusSeconds(Math.max(tokens.expiresInSeconds() - EXPIRY_BUFFER_SECONDS, 30L));
        }
    }

    /**
     * Returns a valid access token from RAM cache or refreshes it transparently using the
     * encrypted refresh token in PostgreSQL. Marks the credential {@code DISCONNECTED} if
     * Google reports the refresh token was revoked ({@code invalid_grant}).
     */
    public synchronized String getValidAccessToken() {
        if (cachedAccessToken != null && Instant.now().isBefore(cachedExpiresAt)) {
            return cachedAccessToken;
        }
        GoogleOAuthCredential credential = credentialRepository
                .findById(GoogleOAuthCredential.CLINIC_CREDENTIAL_ID)
                .orElseThrow(() -> new GoogleApiException(
                        "GOOGLE_NOT_CONNECTED",
                        "Clinic Google Calendar account is not connected.",
                        false,
                        false,
                        null));

        if (!GoogleOAuthCredential.STATUS_CONNECTED.equalsIgnoreCase(credential.getStatus())) {
            throw new GoogleApiException(
                    "GOOGLE_DISCONNECTED",
                    "Clinic Google Calendar connection is disconnected.",
                    false,
                    true,
                    null);
        }

        String refreshToken;
        try {
            refreshToken = cryptoService.decrypt(credential.getEncryptedRefreshToken());
        } catch (Exception ex) {
            markDisconnected("TOKEN_DECRYPT_FAILED");
            throw new GoogleApiException("TOKEN_DECRYPT_FAILED", "Stored Google refresh token could not be decrypted.", false, true, ex);
        }

        try {
            AccessTokenResult refreshed = calendarGateway.refreshAccessToken(refreshToken);
            cachedAccessToken = refreshed.accessToken();
            cachedExpiresAt = Instant.now().plusSeconds(Math.max(refreshed.expiresInSeconds() - EXPIRY_BUFFER_SECONDS, 30L));
            return cachedAccessToken;
        } catch (GoogleApiException ex) {
            if (ex.isAuthRevoked()) {
                markDisconnected(ex.getErrorCode());
            } else {
                recordError(ex.getErrorCode());
            }
            throw ex;
        }
    }

    /** Invalidates the cached access token (for example, if Google returns HTTP 401 mid-flight). */
    public synchronized void clearCachedAccessToken() {
        cachedAccessToken = null;
        cachedExpiresAt = Instant.EPOCH;
    }

    /**
     * Disconnects the clinic Google account: attempts remote token revocation at Google
     * first (best-effort), then always clears the local encrypted token and RAM cache.
     * Returns honest metadata indicating whether remote revocation succeeded.
     */
    @Transactional
    public Map<String, Object> disconnect(String adminPrincipal) {
        if (adminPrincipal == null || adminPrincipal.isBlank()) {
            throw new GoogleApiException(
                    "ADMIN_AUTH_REQUIRED",
                    "Authenticated administrator identity is required to disconnect Google Calendar.",
                    false,
                    false,
                    null);
        }
        clearCachedAccessToken();
        boolean remoteRevoked = false;
        boolean hadStoredToken = false;

        GoogleOAuthCredential existing = credentialRepository
                .findById(GoogleOAuthCredential.CLINIC_CREDENTIAL_ID)
                .orElse(null);

        if (existing != null) {
            if (existing.getEncryptedRefreshToken() != null && !existing.getEncryptedRefreshToken().isBlank()) {
                hadStoredToken = true;
                try {
                    String plaintext = cryptoService.decrypt(existing.getEncryptedRefreshToken());
                    remoteRevoked = calendarGateway.revokeToken(plaintext);
                } catch (Exception ex) {
                    remoteRevoked = false;
                }
            }
            existing.setStatus(GoogleOAuthCredential.STATUS_DISCONNECTED);
            existing.setEncryptedRefreshToken("");
            existing.setUpdatedAt(LocalDateTime.now(ZoneOffset.UTC));
            existing.setLastError(remoteRevoked || !hadStoredToken
                    ? "DISCONNECTED_BY_ADMIN"
                    : "DISCONNECTED_REMOTE_REVOKE_FAILED");
            credentialRepository.save(existing);
        }

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("status", GoogleOAuthCredential.STATUS_DISCONNECTED);
        result.put("remoteRevoked", remoteRevoked);
        result.put("message", remoteRevoked || !hadStoredToken
                ? "Google Calendar disconnected and local credentials cleared."
                : "Local credentials cleared, but remote Google token revocation could not be confirmed.");
        return result;
    }

    /** Returns safe connection metadata only — NEVER returns refresh or access tokens. */
    public Map<String, Object> getSafeStatus() {
        Map<String, Object> status = new LinkedHashMap<>();
        GoogleOAuthCredential cred = credentialRepository
                .findById(GoogleOAuthCredential.CLINIC_CREDENTIAL_ID)
                .orElse(null);
        if (cred == null) {
            status.put("connected", false);
            status.put("status", GoogleOAuthCredential.STATUS_DISCONNECTED);
            status.put("scopes", null);
            status.put("connectedAt", null);
            status.put("lastError", null);
            return status;
        }
        status.put("connected", GoogleOAuthCredential.STATUS_CONNECTED.equalsIgnoreCase(cred.getStatus()));
        status.put("status", cred.getStatus());
        status.put("scopes", cred.getScopes());
        // Always emit unambiguous UTC ISO-8601 Instant string (P3543-MED-03).
        status.put("connectedAt", cred.getConnectedAtUtc() != null ? cred.getConnectedAtUtc().toString() : null);
        status.put("lastError", cred.getLastError());
        return status;
    }

    private void markDisconnected(String errorCode) {
        clearCachedAccessToken();
        credentialRepository.findById(GoogleOAuthCredential.CLINIC_CREDENTIAL_ID).ifPresent(cred -> {
            cred.setStatus(GoogleOAuthCredential.STATUS_DISCONNECTED);
            cred.setLastError(errorCode);
            cred.setUpdatedAt(LocalDateTime.now(ZoneOffset.UTC));
            credentialRepository.save(cred);
        });
    }

    private void recordError(String errorCode) {
        credentialRepository.findById(GoogleOAuthCredential.CLINIC_CREDENTIAL_ID).ifPresent(cred -> {
            cred.setLastError(errorCode);
            cred.setUpdatedAt(LocalDateTime.now(ZoneOffset.UTC));
            credentialRepository.save(cred);
        });
    }

    private String generateSignedState(String adminPrincipal, String purpose) {
        if (stateSecret == null || stateSecret.isBlank()) {
            throw new IllegalStateException(
                    "GOOGLE_OAUTH_STATE_SECRET (or fallback AUTH_TOKEN_SECRET) must be configured for Google OAuth CSRF state.");
        }
        LocalDateTime now = nowUtc();
        pruneExpiredStates(now);

        byte[] nonceBytes = new byte[16];
        secureRandom.nextBytes(nonceBytes);
        String nonce = Base64.getUrlEncoder().withoutPadding().encodeToString(nonceBytes);
        Instant nowInstant = clock.instant();
        Instant expiresAtInstant = nowInstant.plusSeconds(STATE_TTL_SECONDS);
        LocalDateTime expiresAtUtc = LocalDateTime.ofInstant(expiresAtInstant, ZoneOffset.UTC);
        String safeAdmin = adminPrincipal.replace("|", "");

        pendingStateRepository.save(GoogleOAuthPendingState.builder()
                .nonceHash(hashNonce(nonce))
                .adminPrincipal(safeAdmin)
                .purpose(purpose)
                .expiresAt(expiresAtUtc)
                .createdAt(now)
                .build());

        String raw = "google-oauth|" + nonce + "|" + safeAdmin + "|" + purpose + "|" + expiresAtInstant.getEpochSecond();
        String payload = Base64.getUrlEncoder().withoutPadding()
                .encodeToString(raw.getBytes(StandardCharsets.UTF_8));
        return payload + "." + sign(payload);
    }

    /**
     * Validates signature, structure, expiration, expected purpose, and durable
     * single-use nonce digest in PostgreSQL ({@code google_oauth_pending_states}).
     * Atomic conditional {@code DELETE} guarantees at most ONE callback succeeds across
     * restarts and multiple application instances (P3543-MED-04).
     */
    private String verifyAndConsumeSignedState(String state, String expectedPurpose) {
        LocalDateTime now = nowUtc();
        pruneExpiredStates(now);
        if (stateSecret == null || stateSecret.isBlank() || state == null || state.isBlank()) {
            throw new GoogleApiException("INVALID_OAUTH_STATE", "Invalid or missing OAuth state parameter.", false, false, null);
        }
        String[] parts = state.split("\\.");
        if (parts.length != 2) {
            throw new GoogleApiException("INVALID_OAUTH_STATE", "Malformed OAuth state parameter.", false, false, null);
        }
        String expected = sign(parts[0]);
        if (!MessageDigest.isEqual(
                expected.getBytes(StandardCharsets.UTF_8),
                parts[1].getBytes(StandardCharsets.UTF_8))) {
            throw new GoogleApiException("INVALID_OAUTH_STATE", "Invalid OAuth state signature.", false, false, null);
        }
        try {
            String decoded = new String(Base64.getUrlDecoder().decode(parts[0]), StandardCharsets.UTF_8);
            String[] fields = decoded.split("\\|");
            if (fields.length != 5 || !"google-oauth".equals(fields[0])) {
                throw new GoogleApiException("INVALID_OAUTH_STATE", "Invalid OAuth state payload.", false, false, null);
            }
            String nonce = fields[1];
            String adminPrincipal = fields[2];
            String purpose = fields[3];
            long expiresAtEpoch = Long.parseLong(fields[4]);

            if (!expectedPurpose.equals(purpose) || adminPrincipal.isBlank()) {
                throw new GoogleApiException("INVALID_OAUTH_STATE", "OAuth state binding mismatch.", false, false, null);
            }
            String nonceHash = hashNonce(nonce);
            if (clock.instant().getEpochSecond() > expiresAtEpoch) {
                pendingStateRepository.deleteById(nonceHash);
                throw new GoogleApiException("EXPIRED_OAUTH_STATE", "OAuth state has expired.", false, false, null);
            }

            // Atomic DB-backed single-use consumption (survives restarts & multi-instance races).
            int consumed = pendingStateRepository.consumeMatchingState(
                    nonceHash, adminPrincipal, purpose, now);
            if (consumed != 1) {
                throw new GoogleApiException("REPLAYED_OAUTH_STATE", "OAuth state was already used or unknown.", false, false, null);
            }
            return adminPrincipal;
        } catch (GoogleApiException ex) {
            throw ex;
        } catch (Exception ex) {
            throw new GoogleApiException("INVALID_OAUTH_STATE", "OAuth state verification failed.", false, false, ex);
        }
    }

    /** Variant for tests/admin validation checking that a callback state belongs to the expected admin. */
    boolean isStateActiveForAdmin(String state, String expectedAdminPrincipal) {
        if (state == null || expectedAdminPrincipal == null) {
            return false;
        }
        try {
            String[] parts = state.split("\\.");
            if (parts.length != 2) {
                return false;
            }
            String decoded = new String(Base64.getUrlDecoder().decode(parts[0]), StandardCharsets.UTF_8);
            String[] fields = decoded.split("\\|");
            if (fields.length != 5) {
                return false;
            }
            return pendingStateRepository.findById(hashNonce(fields[1]))
                    .filter(pending -> expectedAdminPrincipal.equals(pending.getAdminPrincipal()))
                    .filter(pending -> nowUtc().isBefore(pending.getExpiresAt()))
                    .isPresent();
        } catch (Exception ex) {
            return false;
        }
    }

    private void pruneExpiredStates(LocalDateTime nowUtc) {
        pendingStateRepository.deleteExpiredStates(nowUtc);
    }

    private LocalDateTime nowUtc() {
        return LocalDateTime.ofInstant(clock.instant(), ZoneOffset.UTC);
    }

    static String hashNonce(String nonce) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest(nonce.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (Exception ex) {
            throw new IllegalStateException("Failed to hash OAuth state nonce.", ex);
        }
    }

    private String sign(String data) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(stateSecret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            return Base64.getUrlEncoder().withoutPadding()
                    .encodeToString(mac.doFinal(data.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception ex) {
            throw new IllegalStateException("Failed to sign OAuth state.", ex);
        }
    }

    private String urlEncode(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8);
    }
}
