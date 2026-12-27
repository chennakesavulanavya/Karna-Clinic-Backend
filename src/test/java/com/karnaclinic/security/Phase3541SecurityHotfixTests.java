package com.karnaclinic.security;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.reset;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.time.LocalDate;
import java.util.List;
import java.util.Optional;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

import com.karnaclinic.config.SecurityConfig;
import com.karnaclinic.controller.AdminSettingsController;
import com.karnaclinic.controller.AppointmentController;
import com.karnaclinic.controller.DoctorController;
import com.karnaclinic.controller.HealthController;
import com.karnaclinic.entity.AdminSettings;
import com.karnaclinic.entity.Appointment;
import com.karnaclinic.entity.Doctor;
import com.karnaclinic.entity.DoctorRole;
import com.karnaclinic.repository.AppointmentRepository;
import com.karnaclinic.repository.DoctorRepository;
import com.karnaclinic.service.AdminSettingsService;
import com.karnaclinic.service.AppointmentService;
import com.karnaclinic.service.DoctorService;
import com.karnaclinic.service.FileValidationService;
import com.karnaclinic.service.MeetingAccessService;
import com.karnaclinic.service.ReportAccessService;
import com.karnaclinic.service.SupabaseStorageService;

/**
 * Phase 3.5.41 real Spring Security filter-chain tests verifying closure of all three
 * critical Phase 3.5.40 production findings using synthetic fixtures only:
 * <ol>
 *   <li>{@code GET /api/appointments/all} requires {@code ROLE_ADMIN} (401/403/200).</li>
 *   <li>{@code GET/PUT /api/admin/settings} require {@code ROLE_ADMIN} (401/403/200).</li>
 *   <li>{@code GET /api/doctors/public} returns {@code PublicDoctorDTO} excluding
 *       password hash, email, and phone fields.</li>
 *   <li>Public health check, doctor catalog, slot lookup, and booking remain functional.</li>
 * </ol>
 */
@WebMvcTest(controllers = {
        AppointmentController.class,
        AdminSettingsController.class,
        DoctorController.class,
        HealthController.class
})
@Import({
        SecurityConfig.class,
        BearerTokenAuthFilter.class,
        AuthTokenService.class
})
@TestPropertySource(properties = {
        "AUTH_TOKEN_SECRET=" + Phase3541SecurityHotfixTests.TEST_SECRET,
        "cors.allowed-origins=https://www.karnaclinic.com"
})
class Phase3541SecurityHotfixTests {

    static final String TEST_SECRET = "synthetic-phase3541-auth-secret-32-bytes-minimum!!";

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private AuthTokenService authTokenService;

    @MockitoBean
    private AppointmentService appointmentService;

    @MockitoBean
    private DoctorService doctorService;

    @MockitoBean
    private AdminSettingsService adminSettingsService;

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

    private String adminToken;
    private String doctorToken;

    @BeforeEach
    void setUp() {
        reset(appointmentService, doctorService, adminSettingsService, doctorRepository, meetingAccessService);

        Doctor normalDoctor = Doctor.builder()
                .id(2L)
                .fullName("Dr. Synthetic Consulting")
                .specialization("General Medicine")
                .qualification("MBBS")
                .experience("10 years")
                .bio("Synthetic profile")
                .imageUrl("https://example.test/doc.png")
                .consultationFee(500.0)
                .available(true)
                .active(true)
                .displayOrder(1)
                .role(DoctorRole.DOCTOR)
                .isAdmin(false)
                .email("private.doctor@example.test")
                .phone("9000000001")
                .passwordHash("$2a$10$SyntheticPasswordHashMustNeverLeakToPublic")
                .build();

        AdminSettings settings = AdminSettings.builder()
                .id(1L)
                .username("syntheticadmin")
                .password("$2a$10$SyntheticAdminHashMustNeverLeak")
                .build();

        when(doctorRepository.findById(2L)).thenReturn(Optional.of(normalDoctor));
        when(doctorService.getActiveAvailableDoctors()).thenReturn(List.of(normalDoctor));
        when(adminSettingsService.getAdminSettings()).thenReturn(settings);

        String adminSubject = authTokenService.buildAdminSubject(settings.getUsername(), settings.getPassword());
        adminToken = authTokenService.issueToken(adminSubject, "ADMIN");
        doctorToken = authTokenService.issueToken("2", "DOCTOR");
    }

    @Test
    void appointmentsAll_enforces401Anonymous403Doctor200Admin() throws Exception {
        Appointment synthetic = Appointment.builder()
                .id(101L)
                .appointmentId("KC-SYNTH01")
                .fullName("Synthetic Patient")
                .doctorId(2L)
                .status("BOOKED")
                .meetingStatus("READY")
                .meetingLink("https://meet.google.com/abc-defg-hij")
                .build();
        when(appointmentService.getAllAppointments()).thenReturn(List.of(synthetic));

        mockMvc.perform(get("/api/appointments/all"))
                .andExpect(status().isUnauthorized());

        mockMvc.perform(get("/api/appointments/all")
                        .header("Authorization", "Bearer " + doctorToken))
                .andExpect(status().isForbidden());

        verify(appointmentService, never()).getAllAppointments();

        mockMvc.perform(get("/api/appointments/all")
                        .header("Authorization", "Bearer " + adminToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[0].appointmentId").value("KC-SYNTH01"))
                .andExpect(jsonPath("$[0].meetingLink").doesNotExist());
    }

    @Test
    void adminSettings_enforces401Anonymous403Doctor200AdminAndExcludesPassword() throws Exception {
        when(adminSettingsService.updateAdminSettings(any(), any())).thenReturn(new AdminSettings());

        mockMvc.perform(get("/api/admin/settings"))
                .andExpect(status().isUnauthorized());
        mockMvc.perform(put("/api/admin/settings")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"attacker\",\"password\":\"hacked\"}"))
                .andExpect(status().isUnauthorized());

        mockMvc.perform(get("/api/admin/settings")
                        .header("Authorization", "Bearer " + doctorToken))
                .andExpect(status().isForbidden());
        mockMvc.perform(put("/api/admin/settings")
                        .header("Authorization", "Bearer " + doctorToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"attacker\",\"password\":\"hacked\"}"))
                .andExpect(status().isForbidden());

        verify(adminSettingsService, never()).updateAdminSettings(any(), any());

        mockMvc.perform(get("/api/admin/settings")
                        .header("Authorization", "Bearer " + adminToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.username").value("syntheticadmin"))
                .andExpect(jsonPath("$.password").doesNotExist());

        mockMvc.perform(put("/api/admin/settings")
                        .header("Authorization", "Bearer " + adminToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"syntheticadmin\",\"password\":\"NewStrongPass!123\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.message").value("Admin settings updated successfully"));
    }

    @Test
    void doctorsPublic_excludesPasswordEmailPhoneAndRemainsAccessible() throws Exception {
        mockMvc.perform(get("/api/doctors/public"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[0].id").value(2))
                .andExpect(jsonPath("$[0].fullName").value("Dr. Synthetic Consulting"))
                .andExpect(jsonPath("$[0].consultationFee").value(500.0))
                .andExpect(jsonPath("$[0].passwordHash").doesNotExist())
                .andExpect(jsonPath("$[0].password").doesNotExist())
                .andExpect(jsonPath("$[0].email").doesNotExist())
                .andExpect(jsonPath("$[0].phone").doesNotExist())
                .andExpect(jsonPath("$[0].active").doesNotExist())
                .andExpect(jsonPath("$[0].lastLogin").doesNotExist())
                .andExpect(jsonPath("$[0].role").doesNotExist());

        // Admin doctor CRUD must remain locked down.
        mockMvc.perform(get("/api/doctors/admin/all"))
                .andExpect(status().isUnauthorized());
    }

    @Test
    void publicHealthSlotsAndBooking_remainFunctional() throws Exception {
        when(appointmentService.getAvailableSlots(eq(2L), eq(LocalDate.of(2027, 1, 10))))
                .thenReturn(List.of("9:00 AM", "9:30 AM"));

        Appointment saved = Appointment.builder()
                .id(200L)
                .appointmentId("KC-BOOK200")
                .doctorId(2L)
                .status("PENDING_PAYMENT")
                .paymentStatus("PENDING_PAYMENT")
                .paymentAmount(500)
                .build();
        when(appointmentService.saveAppointment(any(Appointment.class))).thenReturn(saved);
        when(meetingAccessService.generateToken("KC-BOOK200", "PATIENT")).thenReturn("synth.cap.tok");

        mockMvc.perform(get("/api/health"))
                .andExpect(status().isOk())
                .andExpect(content().string("OK"));

        mockMvc.perform(get("/api/appointments/available-slots")
                        .param("doctorId", "2")
                        .param("date", "2027-01-10"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[0]").value("9:00 AM"))
                .andExpect(jsonPath("$[1]").value("9:30 AM"));

        mockMvc.perform(post("/api/appointments")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "fullName": "Synthetic Patient",
                                  "age": 30,
                                  "phone": "9000000099",
                                  "email": "patient@example.test",
                                  "appointmentDate": "2027-01-10",
                                  "slot": "9:00 AM",
                                  "consent": true,
                                  "doctorId": 2
                                }
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.appointmentId").value("KC-BOOK200"))
                .andExpect(jsonPath("$.meetingAccessToken").value("synth.cap.tok"))
                .andExpect(jsonPath("$.meetingLink").doesNotExist());
    }
}
