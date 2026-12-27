package com.karnaclinic.security;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.reset;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.LocalDate;
import java.util.Base64;
import java.util.List;
import java.util.Optional;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

import com.karnaclinic.config.SecurityConfig;
import com.karnaclinic.controller.AdminSettingsController;
import com.karnaclinic.controller.AppointmentController;
import com.karnaclinic.controller.DoctorAppointmentController;
import com.karnaclinic.controller.DoctorAuthController;
import com.karnaclinic.controller.DoctorController;
import com.karnaclinic.controller.GoogleOAuthController;
import com.karnaclinic.controller.HealthController;
import com.karnaclinic.dto.DoctorLoginRequestDTO;
import com.karnaclinic.dto.DoctorLoginResponseDTO;
import com.karnaclinic.entity.AdminSettings;
import com.karnaclinic.entity.Doctor;
import com.karnaclinic.entity.DoctorRole;
import com.karnaclinic.repository.AppointmentRepository;
import com.karnaclinic.repository.DoctorRepository;
import com.karnaclinic.service.AdminSettingsService;
import com.karnaclinic.service.AppointmentService;
import com.karnaclinic.service.DoctorAuthService;
import com.karnaclinic.service.DoctorService;
import com.karnaclinic.service.FileValidationService;
import com.karnaclinic.service.GoogleOAuthService;
import com.karnaclinic.service.MeetingAccessService;
import com.karnaclinic.service.ReportAccessService;
import com.karnaclinic.service.SupabaseStorageService;
import com.karnaclinic.service.impl.DoctorAuthServiceImpl;

/**
 * Phase 3.5.43 coordinated authentication &amp; authorization regression tests using
 * synthetic test fixtures only. Exercises the real Spring Security filter chain
 * ({@link SecurityConfig} + {@link BearerTokenAuthFilter} + {@link AuthTokenService})
 * plus {@link DoctorAuthServiceImpl} fail-closed invariants.
 */
@WebMvcTest(controllers = {
        DoctorAuthController.class,
        DoctorAppointmentController.class,
        DoctorController.class,
        AppointmentController.class,
        AdminSettingsController.class,
        GoogleOAuthController.class,
        HealthController.class
})
@Import({
        SecurityConfig.class,
        BearerTokenAuthFilter.class,
        AuthTokenService.class
})
@TestPropertySource(properties = {
        "AUTH_TOKEN_SECRET=" + Phase3543AuthFixTests.TEST_SECRET,
        "cors.allowed-origins=https://www.karnaclinic.com",
        "FRONTEND_URL=https://www.karnaclinic.com"
})
class Phase3543AuthFixTests {

    static final String TEST_SECRET = "synthetic-phase3543-auth-secret-32-bytes-minimum!!";
    private static final BCryptPasswordEncoder ENCODER = new BCryptPasswordEncoder();

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private AuthTokenService authTokenService;

    @MockitoBean
    private DoctorAuthService doctorAuthService;

    @MockitoBean
    private AppointmentService appointmentService;

    @MockitoBean
    private DoctorService doctorService;

    @MockitoBean
    private AdminSettingsService adminSettingsService;

    @MockitoBean
    private GoogleOAuthService googleOAuthService;

    @MockitoBean
    private DoctorRepository doctorRepository;

    @MockitoBean
    private AppointmentRepository appointmentRepository;

    @MockitoBean
    private MeetingAccessService meetingAccessService;

    @MockitoBean
    private ReportAccessService reportAccessService;

    @MockitoBean
    private FileValidationService fileValidationService;

    @MockitoBean
    private SupabaseStorageService supabaseStorageService;

    private Doctor designatedAdminDoctor;
    private Doctor ordinaryDoctor;
    private Doctor inconsistentAdminDoctor;
    private AdminSettings legacySettings;

    @BeforeEach
    void setUp() {
        reset(doctorAuthService, appointmentService, doctorService, adminSettingsService,
                googleOAuthService, doctorRepository, meetingAccessService);

        designatedAdminDoctor = Doctor.builder()
                .id(1L)
                .fullName("Synthetic Designated Admin")
                .email("admin-doc@example.test")
                .passwordHash(ENCODER.encode("StrongAdminPass!1"))
                .active(true)
                .available(true)
                .role(DoctorRole.ADMIN)
                .isAdmin(true)
                .build();

        ordinaryDoctor = Doctor.builder()
                .id(2L)
                .fullName("Synthetic Ordinary Doctor")
                .email("doc@example.test")
                .passwordHash(ENCODER.encode("StrongDocPass!1"))
                .active(true)
                .available(true)
                .role(DoctorRole.DOCTOR)
                .isAdmin(false)
                .build();

        inconsistentAdminDoctor = Doctor.builder()
                .id(3L)
                .fullName("Synthetic Inconsistent Row")
                .email("inconsistent@example.test")
                .passwordHash(ENCODER.encode("StrongPass!1"))
                .active(true)
                .available(false)
                .role(DoctorRole.ADMIN)
                .isAdmin(false)
                .build();

        legacySettings = AdminSettings.builder()
                .id(1L)
                .username("legacy-admin")
                .password("$2a$10$SyntheticLegacyBcryptHashValueForUnitTestOnly")
                .build();

        when(doctorRepository.findById(1L)).thenReturn(Optional.of(designatedAdminDoctor));
        when(doctorRepository.findById(2L)).thenReturn(Optional.of(ordinaryDoctor));
        when(doctorRepository.findById(3L)).thenReturn(Optional.of(inconsistentAdminDoctor));
        when(adminSettingsService.getAdminSettings()).thenReturn(legacySettings);
        when(googleOAuthService.buildAuthorizationUrl(anyString()))
                .thenReturn("https://accounts.google.com/o/oauth2/v2/auth?state=synthetic");
        when(appointmentService.getAllAppointments()).thenReturn(List.of());
        when(doctorService.getAllDoctors()).thenReturn(List.of(designatedAdminDoctor, ordinaryDoctor));
        when(doctorService.getAvailableDoctors()).thenReturn(List.of(designatedAdminDoctor, ordinaryDoctor));
        when(appointmentService.getAvailableSlots(any(Long.class), any(LocalDate.class))).thenReturn(List.of());
        when(meetingAccessService.canAccessDoctor(1L)).thenReturn(true);
        when(meetingAccessService.canAccessDoctor(2L)).thenReturn(true);
    }

    @Test
    void doctorAuthServiceImpl_issuesIsAdminTrueAndNumericAdminTokenForDesignatedAdmin() {
        DoctorRepository repo = mock(DoctorRepository.class);
        when(repo.findByEmail("admin-doc@example.test")).thenReturn(Optional.of(designatedAdminDoctor));
        when(repo.save(any(Doctor.class))).thenAnswer(inv -> inv.getArgument(0));

        DoctorAuthServiceImpl service = new DoctorAuthServiceImpl(repo, ENCODER, authTokenService);
        DoctorLoginResponseDTO resp = service.login(
                loginRequest("admin-doc@example.test", "StrongAdminPass!1"));

        assertEquals("ADMIN", resp.getRole());
        assertEquals(Boolean.TRUE, resp.getIsAdmin());
        assertEquals(1L, resp.getDoctorId());
        assertNotNull(resp.getToken());

        var principal = authTokenService.verifyToken(resp.getToken());
        assertTrue(principal.isPresent());
        assertEquals("1", principal.get().subject());
        assertEquals("ADMIN", principal.get().role());
    }

    @Test
    void doctorAuthServiceImpl_issuesIsAdminFalseAndDoctorTokenForOrdinaryDoctor() {
        DoctorRepository repo = mock(DoctorRepository.class);
        when(repo.findByEmail("doc@example.test")).thenReturn(Optional.of(ordinaryDoctor));
        when(repo.save(any(Doctor.class))).thenAnswer(inv -> inv.getArgument(0));

        DoctorAuthServiceImpl service = new DoctorAuthServiceImpl(repo, ENCODER, authTokenService);
        DoctorLoginResponseDTO resp = service.login(
                loginRequest("doc@example.test", "StrongDocPass!1"));

        assertEquals("DOCTOR", resp.getRole());
        assertEquals(Boolean.FALSE, resp.getIsAdmin());
        var principal = authTokenService.verifyToken(resp.getToken());
        assertTrue(principal.isPresent());
        assertEquals("2", principal.get().subject());
        assertEquals("DOCTOR", principal.get().role());
    }

    @Test
    void doctorAuthServiceImpl_failsClosedWhenRoleAdminWithoutIsAdminTrue() {
        DoctorRepository repo = mock(DoctorRepository.class);
        when(repo.findByEmail("inconsistent@example.test")).thenReturn(Optional.of(inconsistentAdminDoctor));

        DoctorAuthServiceImpl service = new DoctorAuthServiceImpl(repo, ENCODER, authTokenService);
        assertThrows(RuntimeException.class, () -> service.login(
                loginRequest("inconsistent@example.test", "StrongPass!1")));
        verify(repo, never()).save(any(Doctor.class));
    }

    @Test
    void designatedAdminDoctorToken_canAccessBothDoctorAndAdminIncludingGoogleOAuth() throws Exception {
        String adminDoctorToken = authTokenService.issueToken("1", "ADMIN");

        mockMvc.perform(get("/api/doctor/dashboard/1")
                        .header("Authorization", "Bearer " + adminDoctorToken))
                .andExpect(status().isOk());

        mockMvc.perform(get("/api/appointments/all")
                        .header("Authorization", "Bearer " + adminDoctorToken))
                .andExpect(status().isOk());

        mockMvc.perform(get("/api/admin/settings")
                        .header("Authorization", "Bearer " + adminDoctorToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.password").doesNotExist());

        mockMvc.perform(get("/api/doctors/admin/all")
                        .header("Authorization", "Bearer " + adminDoctorToken))
                .andExpect(status().isOk());

        mockMvc.perform(get("/api/admin/google/oauth/authorize")
                        .header("Authorization", "Bearer " + adminDoctorToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.authorizationUrl").exists());
    }

    @Test
    void ordinaryDoctorToken_canAccessDoctorDashboardButRejectedFromAdminEndpointsWith403() throws Exception {
        String docToken = authTokenService.issueToken("2", "DOCTOR");

        mockMvc.perform(get("/api/doctor/dashboard/2")
                        .header("Authorization", "Bearer " + docToken))
                .andExpect(status().isOk());

        mockMvc.perform(get("/api/appointments/all")
                        .header("Authorization", "Bearer " + docToken))
                .andExpect(status().isForbidden());

        mockMvc.perform(get("/api/admin/settings")
                        .header("Authorization", "Bearer " + docToken))
                .andExpect(status().isForbidden());

        mockMvc.perform(get("/api/doctors/admin/all")
                        .header("Authorization", "Bearer " + docToken))
                .andExpect(status().isForbidden());

        mockMvc.perform(get("/api/admin/google/oauth/authorize")
                        .header("Authorization", "Bearer " + docToken))
                .andExpect(status().isForbidden());
    }

    @Test
    void legacyAdminStampToken_isStillRejectedFromGoogleOAuthAuthorizeWith403() throws Exception {
        String legacySubject = authTokenService.buildAdminSubject(
                legacySettings.getUsername(), legacySettings.getPassword());
        String legacyToken = authTokenService.issueToken(legacySubject, "ADMIN");

        mockMvc.perform(get("/api/admin/google/oauth/authorize")
                        .header("Authorization", "Bearer " + legacyToken))
                .andExpect(status().isForbidden());
    }

    @Test
    void unauthenticatedAndExpiredOrInconsistentTokensReturn401() throws Exception {
        mockMvc.perform(get("/api/appointments/all"))
                .andExpect(status().isUnauthorized());
        mockMvc.perform(get("/api/admin/settings"))
                .andExpect(status().isUnauthorized());
        mockMvc.perform(get("/api/doctor/dashboard/2"))
                .andExpect(status().isUnauthorized());
        mockMvc.perform(get("/api/admin/google/oauth/authorize"))
                .andExpect(status().isUnauthorized());

        String expiredAdminToken = mintExpiredToken("1", "ADMIN");
        mockMvc.perform(get("/api/appointments/all")
                        .header("Authorization", "Bearer " + expiredAdminToken))
                .andExpect(status().isUnauthorized());

        String inconsistentToken = authTokenService.issueToken("3", "ADMIN");
        mockMvc.perform(get("/api/appointments/all")
                        .header("Authorization", "Bearer " + inconsistentToken))
                .andExpect(status().isUnauthorized());
    }

    @Test
    void publicEndpointsRemainAccessibleWithoutAuth() throws Exception {
        mockMvc.perform(get("/api/health"))
                .andExpect(status().isOk());

        mockMvc.perform(get("/api/doctors/public"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[0].passwordHash").doesNotExist())
                .andExpect(jsonPath("$[0].email").doesNotExist())
                .andExpect(jsonPath("$[0].phone").doesNotExist());

        mockMvc.perform(get("/api/appointments/available-slots")
                        .param("doctorId", "2")
                        .param("date", LocalDate.now().plusDays(1).toString()))
                .andExpect(status().isOk());

        when(doctorAuthService.login(any())).thenReturn(new DoctorLoginResponseDTO(
                1L, "Admin", "admin-doc@example.test", null, "Cardiology", "MD", "10",
                "bio", null, 500.0, "ADMIN", authTokenService.issueToken("1", "ADMIN"), true));

        mockMvc.perform(post("/api/doctor/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"email\":\"admin-doc@example.test\",\"password\":\"StrongAdminPass!1\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.role").value("ADMIN"))
                .andExpect(jsonPath("$.isAdmin").value(true))
                .andExpect(jsonPath("$.passwordHash").doesNotExist());

        assertFalse(authTokenService.verifyToken("not-a-valid-token").isPresent());
    }

    private DoctorLoginRequestDTO loginRequest(String email, String password) {
        DoctorLoginRequestDTO req = new DoctorLoginRequestDTO();
        req.setEmail(email);
        req.setPassword(password);
        return req;
    }

    private String mintExpiredToken(String subject, String role) throws Exception {
        long expiredAt = Instant.now().getEpochSecond() - 600L;
        String raw = "v2|" + AuthTokenService.EXPECTED_ISSUER + "|"
                + AuthTokenService.EXPECTED_AUDIENCE + "|exp-jti|"
                + subject + "|" + role + "|" + expiredAt;
        String payload = Base64.getUrlEncoder().withoutPadding()
                .encodeToString(raw.getBytes(StandardCharsets.UTF_8));
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(TEST_SECRET.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        String sig = Base64.getUrlEncoder().withoutPadding()
                .encodeToString(mac.doFinal(payload.getBytes(StandardCharsets.UTF_8)));
        return payload + "." + sig;
    }
}
