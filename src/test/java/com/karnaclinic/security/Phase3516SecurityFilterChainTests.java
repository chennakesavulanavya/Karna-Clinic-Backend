package com.karnaclinic.security;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.reset;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.context.annotation.Import;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.MediaType;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

import com.karnaclinic.config.SecurityConfig;
import com.karnaclinic.config.ValidationExceptionHandler;
import com.karnaclinic.controller.DoctorController;
import com.karnaclinic.controller.DoctorReassignmentController;
import com.karnaclinic.dto.DoctorReassignmentDTOs.ReassignmentResultDTO;
import com.karnaclinic.entity.AdminSettings;
import com.karnaclinic.entity.Doctor;
import com.karnaclinic.entity.DoctorRole;
import com.karnaclinic.repository.AppointmentRepository;
import com.karnaclinic.repository.DoctorRepository;
import com.karnaclinic.service.AdminSettingsService;
import com.karnaclinic.service.AppointmentReassignmentService;
import com.karnaclinic.service.FileValidationService;
import com.karnaclinic.service.MeetingAccessService;
import com.karnaclinic.service.ReportAccessService;
import com.karnaclinic.service.SupabaseStorageService;
import com.karnaclinic.service.impl.DoctorServiceImpl;

import jakarta.servlet.ServletException;

/**
 * Phase 3.5.16 full Spring Security filter-chain integration tests exercising:
 * {@link SecurityConfig}, {@link BearerTokenAuthFilter}, {@link AuthTokenService},
 * {@link ValidationExceptionHandler}, {@link DoctorController}, {@link DoctorServiceImpl},
 * and {@link DoctorReassignmentController} with mocked repositories and zero external calls.
 *
 * <p>Covers P3515-MED-01 (admin/self-delete protection), P3515-MED-02 (real filter-chain
 * RBAC enforcement), and P3515-LOW-01 (narrow exception handling on {@code GET /api/doctors/{id}}).</p>
 */
@WebMvcTest(controllers = { DoctorController.class, DoctorReassignmentController.class })
@Import({
        SecurityConfig.class,
        BearerTokenAuthFilter.class,
        AuthTokenService.class,
        ValidationExceptionHandler.class,
        DoctorServiceImpl.class
})
@TestPropertySource(properties = {
        "AUTH_TOKEN_SECRET=" + Phase3516SecurityFilterChainTests.TEST_SECRET,
        "cors.allowed-origins=http://localhost:5173"
})
class Phase3516SecurityFilterChainTests {

    static final String TEST_SECRET = "synthetic-phase3516-auth-secret-32-bytes-minimum!!";
    private static final String LEGACY_USER = "clinicadmin";
    private static final String LEGACY_HASH = "$2a$10$SyntheticLegacyAdminHashForFilterChainTestOnly12345";

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private AuthTokenService authTokenService;

    @MockitoBean
    private DoctorRepository doctorRepository;

    @MockitoBean
    private AppointmentRepository appointmentRepository;

    @MockitoBean
    private AdminSettingsService adminSettingsService;

    @MockitoBean
    private AppointmentReassignmentService reassignmentService;

    @MockitoBean
    private MeetingAccessService meetingAccessService;

    @MockitoBean
    private ReportAccessService reportAccessService;

    @MockitoBean
    private FileValidationService fileValidationService;

    @MockitoBean
    private SupabaseStorageService supabaseStorageService;

    @MockitoBean
    private PasswordEncoder passwordEncoder;

    private String adminToken;
    private String doctorToken;
    private String inactiveDoctorToken;
    private String inactiveAdminToken;
    private String mismatchedAdminToken;
    private String legacyAdminToken;

    @BeforeEach
    void setUp() {
        Doctor designatedAdmin = doctor(1L, "Designated Admin", true, true, DoctorRole.ADMIN, true);
        Doctor normalDoctor = doctor(2L, "Ordinary Doctor", true, true, DoctorRole.DOCTOR, false);
        Doctor inactiveDoctor = doctor(3L, "Former Doctor", false, false, DoctorRole.DOCTOR, false);
        Doctor inactiveAdmin = doctor(4L, "Inactive Admin", false, false, DoctorRole.ADMIN, true);
        Doctor mismatchedAdmin = doctor(5L, "Mismatch Admin", true, true, DoctorRole.ADMIN, false);

        when(doctorRepository.findById(1L)).thenReturn(Optional.of(designatedAdmin));
        when(doctorRepository.findById(2L)).thenReturn(Optional.of(normalDoctor));
        when(doctorRepository.findById(3L)).thenReturn(Optional.of(inactiveDoctor));
        when(doctorRepository.findById(4L)).thenReturn(Optional.of(inactiveAdmin));
        when(doctorRepository.findById(5L)).thenReturn(Optional.of(mismatchedAdmin));
        when(doctorRepository.save(any(Doctor.class))).thenAnswer(inv -> inv.getArgument(0));

        AdminSettings settings = new AdminSettings();
        settings.setUsername(LEGACY_USER);
        settings.setPassword(LEGACY_HASH);
        when(adminSettingsService.getAdminSettings()).thenReturn(settings);

        when(reassignmentService.listPendingReassignmentsForInactiveDoctors()).thenReturn(List.of());

        adminToken = authTokenService.issueToken("1", "ADMIN");
        doctorToken = authTokenService.issueToken("2", "DOCTOR");
        inactiveDoctorToken = authTokenService.issueToken("3", "DOCTOR");
        inactiveAdminToken = authTokenService.issueToken("4", "ADMIN");
        mismatchedAdminToken = authTokenService.issueToken("5", "ADMIN");
        legacyAdminToken = authTokenService.issueToken(
                authTokenService.buildAdminSubject(LEGACY_USER, LEGACY_HASH), "ADMIN");
    }

    // -------------------------------------------------------------------------
    // Endpoint 1: /api/admin/consultations/**
    // -------------------------------------------------------------------------

    @Test
    void consultationsEndpoints_enforceFullSecurityFilterChain() throws Exception {
        mockMvc.perform(get("/api/admin/consultations/pending-reassignments"))
                .andExpect(status().isUnauthorized());

        mockMvc.perform(get("/api/admin/consultations/pending-reassignments")
                        .header("Authorization", "Bearer invalid.token.value"))
                .andExpect(status().isUnauthorized());

        mockMvc.perform(get("/api/admin/consultations/pending-reassignments")
                        .header("Authorization", "Bearer " + doctorToken))
                .andExpect(status().isForbidden());

        mockMvc.perform(get("/api/admin/consultations/pending-reassignments")
                        .header("Authorization", "Bearer " + inactiveDoctorToken))
                .andExpect(status().isUnauthorized());

        mockMvc.perform(get("/api/admin/consultations/pending-reassignments")
                        .header("Authorization", "Bearer " + inactiveAdminToken))
                .andExpect(status().isUnauthorized());

        mockMvc.perform(get("/api/admin/consultations/pending-reassignments")
                        .header("Authorization", "Bearer " + mismatchedAdminToken))
                .andExpect(status().isUnauthorized());

        mockMvc.perform(get("/api/admin/consultations/pending-reassignments")
                        .header("Authorization", "Bearer " + adminToken))
                .andExpect(status().isOk());

        mockMvc.perform(get("/api/admin/consultations/pending-reassignments")
                        .header("Authorization", "Bearer " + legacyAdminToken))
                .andExpect(status().isOk());
    }

    // -------------------------------------------------------------------------
    // Endpoint 2: PUT /api/doctors/admin/{id}/active
    // -------------------------------------------------------------------------

    @Test
    void doctorActiveEndpoint_enforcesFilterChainAndDeactivationGuards() throws Exception {
        mockMvc.perform(put("/api/doctors/admin/2/active")
                        .contentType(MediaType.APPLICATION_JSON).content("{\"active\":false}"))
                .andExpect(status().isUnauthorized());

        mockMvc.perform(put("/api/doctors/admin/2/active")
                        .header("Authorization", "Bearer " + doctorToken)
                        .contentType(MediaType.APPLICATION_JSON).content("{\"active\":false}"))
                .andExpect(status().isForbidden());

        // Self-deactivation rejected (409).
        mockMvc.perform(put("/api/doctors/admin/1/active")
                        .header("Authorization", "Bearer " + adminToken)
                        .contentType(MediaType.APPLICATION_JSON).content("{\"active\":false}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.error").value("DEACTIVATION_NOT_ALLOWED"));

        // Legacy admin_settings cannot bypass designated-admin deactivation guard (409).
        mockMvc.perform(put("/api/doctors/admin/1/active")
                        .header("Authorization", "Bearer " + legacyAdminToken)
                        .contentType(MediaType.APPLICATION_JSON).content("{\"active\":false}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.error").value("DEACTIVATION_NOT_ALLOWED"));

        // Authorized admin can deactivate ordinary doctor (200).
        mockMvc.perform(put("/api/doctors/admin/2/active")
                        .header("Authorization", "Bearer " + adminToken)
                        .contentType(MediaType.APPLICATION_JSON).content("{\"active\":false}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.active").value(false))
                .andExpect(jsonPath("$.available").value(false));
    }

    // -------------------------------------------------------------------------
    // Endpoint 3: DELETE /api/doctors/admin/{id} (P3515-MED-01)
    // -------------------------------------------------------------------------

    @Test
    void doctorDeleteEndpoint_enforcesFilterChainAndBlocksAdminAndSelfDelete() throws Exception {
        mockMvc.perform(delete("/api/doctors/admin/2"))
                .andExpect(status().isUnauthorized());

        mockMvc.perform(delete("/api/doctors/admin/2")
                        .header("Authorization", "Bearer " + doctorToken))
                .andExpect(status().isForbidden());

        // Designated admin self-deletion blocked (409 DOCTOR_DELETION_NOT_ALLOWED).
        mockMvc.perform(delete("/api/doctors/admin/1")
                        .header("Authorization", "Bearer " + adminToken))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.error").value("DOCTOR_DELETION_NOT_ALLOWED"));
        verify(doctorRepository, never()).deleteById(1L);

        // Legacy admin_settings attempting designated-admin deletion blocked (409).
        mockMvc.perform(delete("/api/doctors/admin/1")
                        .header("Authorization", "Bearer " + legacyAdminToken))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.error").value("DOCTOR_DELETION_NOT_ALLOWED"));
        verify(doctorRepository, never()).deleteById(1L);

        // Ordinary non-admin unreferenced deletion succeeds (204).
        mockMvc.perform(delete("/api/doctors/admin/2")
                        .header("Authorization", "Bearer " + adminToken))
                .andExpect(status().isNoContent());
        verify(doctorRepository).deleteById(2L);

        // Missing doctor ID remains idempotent (204).
        when(doctorRepository.findById(999L)).thenReturn(Optional.empty());
        mockMvc.perform(delete("/api/doctors/admin/999")
                        .header("Authorization", "Bearer " + adminToken))
                .andExpect(status().isNoContent());
        verify(doctorRepository, never()).deleteById(999L);

        // Referenced ordinary doctor deletion blocked by FK -> 409 DOCTOR_HAS_RECORDS.
        doThrow(new DataIntegrityViolationException("fk_appointments_doctor"))
                .when(doctorRepository).deleteById(3L);
        mockMvc.perform(delete("/api/doctors/admin/3")
                        .header("Authorization", "Bearer " + adminToken))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.error").value("DOCTOR_HAS_RECORDS"));
    }

    @Test
    void doctorService_blocksSelfDeletionEvenWhenIsAdminIsFalse() {
        DoctorServiceImpl svc = new DoctorServiceImpl(doctorRepository, passwordEncoder);
        assertThatThrownBy(() -> svc.deleteDoctor(2L, "2"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("your own account");
        verify(doctorRepository, never()).deleteById(2L);
    }

    // -------------------------------------------------------------------------
    // P3515-LOW-01: GET /api/doctors/{id} narrow exception handling
    // -------------------------------------------------------------------------

    @Test
    void getDoctor_returns200ForActive404ForMissingAndDoesNotMaskDbFailureAs404() throws Exception {
        mockMvc.perform(get("/api/doctors/2"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.id").value(2));

        when(doctorRepository.findById(404L)).thenReturn(Optional.empty());
        mockMvc.perform(get("/api/doctors/404"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.error").value("NOT_FOUND"));

        when(doctorRepository.findById(500L))
                .thenThrow(new DataAccessResourceFailureException("Simulated DB outage"));
        Throwable thrown = org.assertj.core.api.Assertions.catchThrowable(
                () -> mockMvc.perform(get("/api/doctors/500")));
        assertThat(thrown)
                .isInstanceOf(ServletException.class)
                .hasCauseInstanceOf(DataAccessResourceFailureException.class);
    }

    // -------------------------------------------------------------------------
    // Phase 3.5.18 (P3517-LOW-02): Additional real filter-chain scenarios
    // -------------------------------------------------------------------------

    @Test
    void expiredValidSignatureToken_isRejectedWith401WithoutCallingProtectedService() throws Exception {
        String validFuture = mintSignedV2Token("1", "ADMIN", Instant.now().getEpochSecond() + 120);
        assertThat(authTokenService.verifyToken(validFuture)).isPresent();

        String expiredValidSig = mintSignedV2Token("1", "ADMIN", Instant.now().getEpochSecond() - 120);
        assertThat(authTokenService.verifyToken(expiredValidSig)).isEmpty();

        reset(reassignmentService);
        mockMvc.perform(get("/api/admin/consultations/pending-reassignments")
                        .header("Authorization", "Bearer " + expiredValidSig))
                .andExpect(status().isUnauthorized());
        verify(reassignmentService, never()).listPendingReassignmentsForInactiveDoctors();
    }

    @Test
    void getDoctor_inactiveDoctorReturns404WithoutExposingDetailsThroughFilterChain() throws Exception {
        mockMvc.perform(get("/api/doctors/3"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.error").value("NOT_FOUND"))
                .andExpect(content().string(org.hamcrest.Matchers.not(
                        org.hamcrest.Matchers.containsString("Former Doctor"))));
    }

    @Test
    void reassignEndpoint_enforcesFullFilterChainAndPreventsUnauthorizedServiceCalls() throws Exception {
        String expiredValidSig = mintSignedV2Token("1", "ADMIN", Instant.now().getEpochSecond() - 60);
        String body = "{\"targetDoctorId\":2,\"expectedPreviousDoctorId\":3,\"reason\":\"Cover\"}";

        reset(reassignmentService);
        mockMvc.perform(post("/api/admin/consultations/appointments/50/reassign")
                        .contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isUnauthorized());

        mockMvc.perform(post("/api/admin/consultations/appointments/50/reassign")
                        .header("Authorization", "Bearer invalid.token.value")
                        .contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isUnauthorized());

        mockMvc.perform(post("/api/admin/consultations/appointments/50/reassign")
                        .header("Authorization", "Bearer " + expiredValidSig)
                        .contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isUnauthorized());

        mockMvc.perform(post("/api/admin/consultations/appointments/50/reassign")
                        .header("Authorization", "Bearer " + doctorToken)
                        .contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isForbidden());

        verify(reassignmentService, never()).reassignAppointment(any(), any(), any());

        when(reassignmentService.reassignAppointment(eq(50L), any(), any()))
                .thenReturn(ReassignmentResultDTO.builder().auditId(10L).outcome("REASSIGNED").build());

        mockMvc.perform(post("/api/admin/consultations/appointments/50/reassign")
                        .header("Authorization", "Bearer " + adminToken)
                        .contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.outcome").value("REASSIGNED"));
        verify(reassignmentService).reassignAppointment(eq(50L), any(), eq("1"));

        mockMvc.perform(post("/api/admin/consultations/appointments/50/reassign")
                        .header("Authorization", "Bearer " + legacyAdminToken)
                        .contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.outcome").value("REASSIGNED"));
        verify(reassignmentService).reassignAppointment(eq(50L), any(), eq("admin_settings"));
    }

    @Test
    void nonDesignatedRoleAdmin_selfDeleteIsDeniedByFilterChainWithoutDeleting() throws Exception {
        // BearerTokenAuthFilter rejects role=ADMIN with is_admin=false before reaching controller.
        mockMvc.perform(delete("/api/doctors/admin/5")
                        .header("Authorization", "Bearer " + mismatchedAdminToken))
                .andExpect(status().isUnauthorized());
        verify(doctorRepository, never()).deleteById(5L);
    }

    private String mintSignedV2Token(String subject, String role, long expiresAtEpochSeconds) throws Exception {
        String payload = "v2|" + AuthTokenService.EXPECTED_ISSUER + "|" + AuthTokenService.EXPECTED_AUDIENCE
                + "|" + UUID.randomUUID() + "|" + subject + "|" + role + "|" + expiresAtEpochSeconds;
        String encoded = Base64.getUrlEncoder().withoutPadding()
                .encodeToString(payload.getBytes(StandardCharsets.UTF_8));
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(TEST_SECRET.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        String sig = Base64.getUrlEncoder().withoutPadding()
                .encodeToString(mac.doFinal(encoded.getBytes(StandardCharsets.UTF_8)));
        return encoded + "." + sig;
    }

    private Doctor doctor(Long id, String name, Boolean active, Boolean available, DoctorRole role, Boolean isAdmin) {
        Doctor d = new Doctor();
        d.setId(id);
        d.setFullName(name);
        d.setSpecialization("General Medicine");
        d.setActive(active);
        d.setAvailable(available);
        d.setRole(role);
        d.setIsAdmin(isAdmin);
        return d;
    }
}
