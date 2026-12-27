package com.karnaclinic.security;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.reset;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

import com.karnaclinic.config.SecurityConfig;
import com.karnaclinic.controller.GoogleOAuthController;
import com.karnaclinic.entity.AdminSettings;
import com.karnaclinic.entity.Doctor;
import com.karnaclinic.entity.DoctorRole;
import com.karnaclinic.entity.GoogleOAuthCredential;
import com.karnaclinic.entity.GoogleOAuthPendingState;
import com.karnaclinic.repository.AppointmentRepository;
import com.karnaclinic.repository.DoctorRepository;
import com.karnaclinic.repository.GoogleOAuthCredentialRepository;
import com.karnaclinic.repository.GoogleOAuthPendingStateRepository;
import com.karnaclinic.service.AdminSettingsService;
import com.karnaclinic.service.GoogleCalendarGateway;
import com.karnaclinic.service.GoogleCalendarGateway.GoogleApiException;
import com.karnaclinic.service.GoogleCalendarGateway.TokenExchangeResult;
import com.karnaclinic.service.GoogleOAuthService;
import com.karnaclinic.service.GoogleTokenCryptoService;
import com.karnaclinic.service.MeetingAccessService;
import com.karnaclinic.service.ReportAccessService;

/**
 * Phase 3.5.42 / 3.5.44 tests verifying:
 * <ul>
 *   <li>Real Spring Security filter-chain RBAC and designated-admin-doctor exclusion of
 *       legacy {@code admin_settings} tokens on OAuth connect/disconnect (P3543-MED-01).</li>
 *   <li>Canonical {@code FRONTEND_URL} callback redirects and open-redirect rejection (P3543-MED-02).</li>
 *   <li>Unambiguous UTC ISO-8601 {@code connectedAt} serialization (P3543-MED-03).</li>
 *   <li>Durable single-use OAuth state persistence across simulated restarts, atomic
 *       replay rejection, expiry cleanup, and invalid signature handling (P3543-MED-04).</li>
 * </ul>
 */
@WebMvcTest(controllers = GoogleOAuthController.class)
@Import({
        SecurityConfig.class,
        BearerTokenAuthFilter.class,
        AuthTokenService.class
})
@TestPropertySource(properties = {
        "AUTH_TOKEN_SECRET=" + Phase3542GoogleOAuthControllerTests.TEST_AUTH_SECRET,
        "FRONTEND_URL=https://www.karnaclinic.com",
        "cors.allowed-origins=http://localhost:5173,https://www.karnaclinic.com"
})
class Phase3542GoogleOAuthControllerTests {

    static final String TEST_AUTH_SECRET = "synthetic-phase3542-auth-secret-32-bytes-minimum!!";
    private static final String TEST_STATE_SECRET = "synthetic-phase3542-state-secret-32-bytes-minimum!";
    private static final String TEST_AES_KEY_B64 = "MDEyMzQ1Njc4OWFiY2RlZjAxMjM0NTY3ODlhYmNkZWY=";
    private static final String MOCK_AUTH_URL =
            "https://accounts.google.com/o/oauth2/v2/auth?client_id=test&state=abc";

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private AuthTokenService authTokenService;

    @MockitoBean
    private GoogleOAuthService googleOAuthService;

    @MockitoBean
    private DoctorRepository doctorRepository;

    @MockitoBean
    private AdminSettingsService adminSettingsService;

    @MockitoBean
    private AppointmentRepository appointmentRepository;

    @MockitoBean
    private MeetingAccessService meetingAccessService;

    @MockitoBean
    private ReportAccessService reportAccessService;

    private String designatedAdminToken;
    private String legacyAdminToken;
    private String doctorToken;

    @BeforeEach
    void setUp() {
        reset(googleOAuthService, doctorRepository, adminSettingsService);

        Doctor designatedAdmin = Doctor.builder()
                .id(1L)
                .fullName("Synthetic Admin Doctor")
                .role(DoctorRole.ADMIN)
                .isAdmin(true)
                .active(true)
                .build();
        Doctor normalDoctor = Doctor.builder()
                .id(2L)
                .fullName("Synthetic Consulting Doctor")
                .role(DoctorRole.DOCTOR)
                .isAdmin(false)
                .active(true)
                .build();
        AdminSettings legacySettings = AdminSettings.builder()
                .id(1L)
                .username("legacyadmin")
                .password("$2a$10$SyntheticLegacyAdminHashForTestOnly1234567890")
                .build();

        when(doctorRepository.findById(1L)).thenReturn(Optional.of(designatedAdmin));
        when(doctorRepository.findById(2L)).thenReturn(Optional.of(normalDoctor));
        when(adminSettingsService.getAdminSettings()).thenReturn(legacySettings);

        designatedAdminToken = authTokenService.issueToken("1", "ADMIN");
        String legacySubject = authTokenService.buildAdminSubject(
                legacySettings.getUsername(), legacySettings.getPassword());
        legacyAdminToken = authTokenService.issueToken(legacySubject, "ADMIN");
        doctorToken = authTokenService.issueToken("2", "DOCTOR");
    }

    private GoogleOAuthPendingStateRepository createSimulatedDurableStateRepo(
            Map<String, GoogleOAuthPendingState> store) {
        GoogleOAuthPendingStateRepository repo = mock(GoogleOAuthPendingStateRepository.class);
        when(repo.save(any(GoogleOAuthPendingState.class))).thenAnswer(inv -> {
            GoogleOAuthPendingState row = inv.getArgument(0);
            store.put(row.getNonceHash(), row);
            return row;
        });
        when(repo.findById(anyString())).thenAnswer(inv -> Optional.ofNullable(store.get(inv.getArgument(0))));
        when(repo.consumeMatchingState(anyString(), anyString(), anyString(), any(LocalDateTime.class)))
                .thenAnswer(inv -> {
                    String hash = inv.getArgument(0);
                    String admin = inv.getArgument(1);
                    String purpose = inv.getArgument(2);
                    LocalDateTime now = inv.getArgument(3);
                    GoogleOAuthPendingState existing = store.get(hash);
                    if (existing != null
                            && existing.getAdminPrincipal().equals(admin)
                            && existing.getPurpose().equals(purpose)
                            && existing.getExpiresAt().isAfter(now)) {
                        return store.remove(hash, existing) ? 1 : 0;
                    }
                    return 0;
                });
        when(repo.deleteExpiredStates(any(LocalDateTime.class))).thenAnswer(inv -> {
            LocalDateTime now = inv.getArgument(0);
            int before = store.size();
            store.entrySet().removeIf(e -> !e.getValue().getExpiresAt().isAfter(now));
            return before - store.size();
        });
        return repo;
    }

    @Test
    void anonymousCaller_isRejected401OnAllAdminOAuthEndpoints() throws Exception {
        mockMvc.perform(get("/api/admin/google/oauth/status"))
                .andExpect(status().isUnauthorized());
        mockMvc.perform(get("/api/admin/google/oauth/authorize"))
                .andExpect(status().isUnauthorized());
        mockMvc.perform(post("/api/admin/google/oauth/disconnect"))
                .andExpect(status().isUnauthorized());

        verify(googleOAuthService, never()).getSafeStatus();
        verify(googleOAuthService, never()).buildAuthorizationUrl(any());
        verify(googleOAuthService, never()).disconnect(any());
    }

    @Test
    void nonAdminDoctor_isRejected403OnAllAdminOAuthEndpoints() throws Exception {
        mockMvc.perform(get("/api/admin/google/oauth/status")
                        .header("Authorization", "Bearer " + doctorToken))
                .andExpect(status().isForbidden());
        mockMvc.perform(get("/api/admin/google/oauth/authorize")
                        .header("Authorization", "Bearer " + doctorToken))
                .andExpect(status().isForbidden());
        mockMvc.perform(post("/api/admin/google/oauth/disconnect")
                        .header("Authorization", "Bearer " + doctorToken))
                .andExpect(status().isForbidden());

        verify(googleOAuthService, never()).getSafeStatus();
        verify(googleOAuthService, never()).buildAuthorizationUrl(any());
        verify(googleOAuthService, never()).disconnect(any());
    }

    @Test
    void legacyAdminSettingsAccount_cannotConnectOrDisconnectGoogleCalendar() throws Exception {
        when(googleOAuthService.getSafeStatus()).thenReturn(Map.of(
                "connected", false,
                "status", "DISCONNECTED"));

        mockMvc.perform(get("/api/admin/google/oauth/status")
                        .header("Authorization", "Bearer " + legacyAdminToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.canManageConnection").value(false));

        mockMvc.perform(get("/api/admin/google/oauth/authorize")
                        .header("Authorization", "Bearer " + legacyAdminToken))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.error").value(
                        "Only the designated admin doctor may connect Google Calendar."));

        mockMvc.perform(post("/api/admin/google/oauth/disconnect")
                        .header("Authorization", "Bearer " + legacyAdminToken))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.error").value(
                        "Only the designated admin doctor may disconnect Google Calendar."));

        verify(googleOAuthService, never()).buildAuthorizationUrl(any());
        verify(googleOAuthService, never()).disconnect(any());
    }

    @Test
    void designatedAdmin_receivesSafeStatusWithUtcAndCanManageConnection() throws Exception {
        Map<String, Object> safeStatus = new LinkedHashMap<>();
        safeStatus.put("connected", true);
        safeStatus.put("status", "CONNECTED");
        safeStatus.put("scopes", "https://www.googleapis.com/auth/calendar.events");
        safeStatus.put("connectedAt", "2026-12-26T08:00:00Z");
        safeStatus.put("lastError", null);

        when(googleOAuthService.getSafeStatus()).thenReturn(safeStatus);
        when(googleOAuthService.buildAuthorizationUrl("1")).thenReturn(MOCK_AUTH_URL);
        when(googleOAuthService.disconnect("1")).thenReturn(Map.of(
                "status", "DISCONNECTED",
                "remoteRevoked", true,
                "message", "Google Calendar disconnected and local credentials cleared."));

        mockMvc.perform(get("/api/admin/google/oauth/status")
                        .header("Authorization", "Bearer " + designatedAdminToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.connected").value(true))
                .andExpect(jsonPath("$.canManageConnection").value(true))
                .andExpect(jsonPath("$.connectedAt").value("2026-12-26T08:00:00Z"))
                .andExpect(jsonPath("$.encryptedRefreshToken").doesNotExist())
                .andExpect(jsonPath("$.refreshToken").doesNotExist())
                .andExpect(jsonPath("$.accessToken").doesNotExist());

        mockMvc.perform(get("/api/admin/google/oauth/authorize")
                        .header("Authorization", "Bearer " + designatedAdminToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.authorizationUrl").value(MOCK_AUTH_URL));

        mockMvc.perform(post("/api/admin/google/oauth/disconnect")
                        .header("Authorization", "Bearer " + designatedAdminToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("DISCONNECTED"))
                .andExpect(jsonPath("$.remoteRevoked").value(true));
    }

    @Test
    void callback_redirectsBackToCanonicalAdminSettingsOnSuccessDeniedAndFailure() throws Exception {
        mockMvc.perform(get("/oauth2/callback/google")
                        .param("code", "synthetic-code")
                        .param("state", "synthetic-state"))
                .andExpect(status().isFound())
                .andExpect(header().string(
                        "Location",
                        "https://www.karnaclinic.com/admin/settings?googleCalendar=connected"));
        verify(googleOAuthService).handleOAuthCallback("synthetic-code", "synthetic-state");

        mockMvc.perform(get("/oauth2/callback/google")
                        .param("error", "access_denied"))
                .andExpect(status().isFound())
                .andExpect(header().string(
                        "Location",
                        "https://www.karnaclinic.com/admin/settings?googleCalendar=error&reason=ACCESS_DENIED"));

        org.mockito.Mockito.doThrow(
                        new GoogleApiException("EXPIRED_OAUTH_STATE", "expired", false, false, null))
                .when(googleOAuthService).handleOAuthCallback(eq("old"), eq("bad"));
        mockMvc.perform(get("/oauth2/callback/google")
                        .param("code", "old")
                        .param("state", "bad"))
                .andExpect(status().isFound())
                .andExpect(header().string(
                        "Location",
                        "https://www.karnaclinic.com/admin/settings?googleCalendar=error&reason=EXPIRED_OAUTH_STATE"));
    }

    @Test
    void callback_fallsBackToPlainTextWhenFrontendUrlBlankOrUnsafe() {
        GoogleOAuthService svc = mock(GoogleOAuthService.class);
        GoogleOAuthController plainController = new GoogleOAuthController(svc, doctorRepository);
        ResponseEntity<String> ok = plainController.handleCallback("code", "state", null);
        assertThat(ok.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(ok.getBody()).contains("Google Calendar connected successfully");

        GoogleOAuthController unsafeController = new GoogleOAuthController(
                svc, doctorRepository, "javascript:alert(1)");
        ResponseEntity<String> unsafe = unsafeController.handleCallback("code", "state", null);
        assertThat(unsafe.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(unsafe.getHeaders().getLocation()).isNull();
    }

    @Test
    void durableOAuthState_survivesSimulatedRestartRejectsReplayExpiryAndSerializesUtc() throws Exception {
        Map<String, GoogleOAuthPendingState> sharedDbTable = new ConcurrentHashMap<>();
        GoogleOAuthPendingStateRepository dbRepo = createSimulatedDurableStateRepo(sharedDbTable);
        GoogleOAuthCredentialRepository credRepo = mock(GoogleOAuthCredentialRepository.class);
        GoogleCalendarGateway gateway = mock(GoogleCalendarGateway.class);
        GoogleTokenCryptoService crypto = new GoogleTokenCryptoService(TEST_AES_KEY_B64);
        Instant t0 = Instant.parse("2026-12-26T08:00:00Z");

        // Instance A initiates OAuth consent and persists SHA-256 nonce hash in DB.
        GoogleOAuthService instanceA = new GoogleOAuthService(
                credRepo,
                dbRepo,
                gateway,
                crypto,
                "synthetic-client-id",
                "https://backend.example.test/oauth2/callback/google",
                TEST_STATE_SECRET,
                Clock.fixed(t0, ZoneOffset.UTC));

        String authUrl = instanceA.buildAuthorizationUrl("1");
        String stateParam = authUrl.substring(authUrl.indexOf("&state=") + 7);
        String decodedState = java.net.URLDecoder.decode(stateParam, java.nio.charset.StandardCharsets.UTF_8);
        assertThat(sharedDbTable).hasSize(1);

        // Simulated restart / second app instance handles the callback against the same DB table.
        GoogleOAuthService instanceB = new GoogleOAuthService(
                credRepo,
                dbRepo,
                gateway,
                crypto,
                "synthetic-client-id",
                "https://backend.example.test/oauth2/callback/google",
                TEST_STATE_SECRET,
                Clock.fixed(t0.plusSeconds(120), ZoneOffset.UTC));

        when(gateway.exchangeAuthorizationCode(
                eq("auth-code-1"),
                eq("https://backend.example.test/oauth2/callback/google")))
                .thenReturn(new TokenExchangeResult(
                        "synthetic-access",
                        3600L,
                        "synthetic-refresh-token",
                        "https://www.googleapis.com/auth/calendar.events"));

        instanceB.handleOAuthCallback("auth-code-1", decodedState);
        verify(credRepo).save(any(GoogleOAuthCredential.class));
        assertThat(sharedDbTable).isEmpty();

        // Replay must fail closed across instances.
        assertThatThrownBy(() -> instanceB.handleOAuthCallback("auth-code-2", decodedState))
                .isInstanceOf(GoogleApiException.class)
                .hasFieldOrPropertyWithValue("errorCode", "REPLAYED_OAUTH_STATE");

        // Tampered state must fail closed.
        assertThatThrownBy(() -> instanceB.handleOAuthCallback("auth-code-3", "tampered.state"))
                .isInstanceOf(GoogleApiException.class)
                .hasFieldOrPropertyWithValue("errorCode", "INVALID_OAUTH_STATE");

        // Expired state must fail closed and be purged.
        String expiredRaw = "google-oauth|expirednonce|1|CONNECT|" + (t0.getEpochSecond() - 60);
        String expiredPayload = Base64.getUrlEncoder().withoutPadding()
                .encodeToString(expiredRaw.getBytes(java.nio.charset.StandardCharsets.UTF_8));
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(TEST_STATE_SECRET.getBytes(java.nio.charset.StandardCharsets.UTF_8), "HmacSHA256"));
        String expiredSig = Base64.getUrlEncoder().withoutPadding()
                .encodeToString(mac.doFinal(expiredPayload.getBytes(java.nio.charset.StandardCharsets.UTF_8)));
        assertThatThrownBy(() -> instanceB.handleOAuthCallback("auth-code-4", expiredPayload + "." + expiredSig))
                .isInstanceOf(GoogleApiException.class)
                .hasFieldOrPropertyWithValue("errorCode", "EXPIRED_OAUTH_STATE");

        // getSafeStatus() must serialize UTC LocalDateTime as unambiguous ISO-8601 Instant with 'Z'.
        GoogleOAuthCredential savedCred = GoogleOAuthCredential.builder()
                .id(GoogleOAuthCredential.CLINIC_CREDENTIAL_ID)
                .encryptedRefreshToken(crypto.encrypt("synthetic-refresh-token"))
                .scopes("https://www.googleapis.com/auth/calendar.events")
                .status(GoogleOAuthCredential.STATUS_CONNECTED)
                .connectedAt(LocalDateTime.ofInstant(t0, ZoneOffset.UTC))
                .updatedAt(LocalDateTime.ofInstant(t0, ZoneOffset.UTC))
                .build();
        when(credRepo.findById(GoogleOAuthCredential.CLINIC_CREDENTIAL_ID)).thenReturn(Optional.of(savedCred));

        Map<String, Object> status = instanceB.getSafeStatus();
        assertThat(status)
                .containsEntry("connected", true)
                .containsEntry("connectedAt", "2026-12-26T08:00:00Z")
                .doesNotContainKeys("refreshToken", "encryptedRefreshToken", "accessToken");
    }

    @Test
    void callback_returns400TextOnErrorWithoutFrontendUrlAndRejectsInvalidBearer() throws Exception {
        GoogleOAuthController plain = new GoogleOAuthController(googleOAuthService, doctorRepository);
        ResponseEntity<String> res = plain.handleCallback(null, null, "access_denied");
        assertThat(res.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(res.getBody()).contains("denied or failed");
        mockMvc.perform(get("/api/admin/google/oauth/status")
                        .header("Authorization", "Bearer invalid.token.here"))
                .andExpect(status().isUnauthorized())
                .andExpect(content().contentTypeCompatibleWith("application/json"));
    }
}
