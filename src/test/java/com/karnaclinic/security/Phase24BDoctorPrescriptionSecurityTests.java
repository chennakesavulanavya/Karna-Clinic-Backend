package com.karnaclinic.security;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import com.karnaclinic.controller.DoctorController;
import com.karnaclinic.controller.PrescriptionController;
import com.karnaclinic.dto.AdminDoctorDTO;
import com.karnaclinic.dto.DoctorLoginResponseDTO;
import com.karnaclinic.dto.PublicDoctorDTO;
import com.karnaclinic.entity.Appointment;
import com.karnaclinic.entity.Doctor;
import com.karnaclinic.entity.DoctorRole;
import com.karnaclinic.entity.Prescription;
import com.karnaclinic.repository.AppointmentRepository;
import com.karnaclinic.repository.DoctorRepository;
import com.karnaclinic.repository.PrescriptionRepository;
import com.karnaclinic.service.DoctorService;
import com.karnaclinic.service.EmailService;
import com.karnaclinic.service.FileValidationService;
import com.karnaclinic.service.MeetingAccessService;
import com.karnaclinic.service.PrescriptionAccessService;
import com.karnaclinic.service.PrescriptionPdfService;
import com.karnaclinic.service.PrescriptionService;
import com.karnaclinic.service.SupabaseStorageService;
import com.karnaclinic.service.WhatsAppService;

/**
 * Phase 2.4B regression tests closing:
 * <ul>
 *   <li>P23-CRIT-03: Doctor {@code passwordHash} and raw entity serialization exposure.</li>
 *   <li>P23-CRIT-04: Public sequential prescription IDOR and missing doctor ownership checks.</li>
 * </ul>
 * Uses isolated synthetic test data and mocks — zero DB connections or real credentials.
 */
@ExtendWith(MockitoExtension.class)
class Phase24BDoctorPrescriptionSecurityTests {

    private static final String TEST_HMAC_SECRET = "phase24b-test-hmac-secret-not-for-prod-1234";
    private static final String FAKE_BCRYPT_HASH = "$2a$10$SyntheticHashMustNeverSerializeToClients";

    @Mock
    private DoctorService doctorService;
    @Mock
    private DoctorRepository doctorRepository;
    @Mock
    private PrescriptionRepository prescriptionRepository;
    @Mock
    private AppointmentRepository appointmentRepository;
    @Mock
    private EmailService emailService;
    @Mock
    private WhatsAppService whatsAppService;
    @Mock
    private PrescriptionPdfService prescriptionPdfService;

    private MeetingAccessService meetingAccessService;
    private PrescriptionAccessService prescriptionAccessService;
    private PrescriptionService prescriptionService;
    private PrescriptionController prescriptionController;
    private ObjectMapper mapper;

    @BeforeEach
    void setUp() {
        SecurityContextHolder.clearContext();
        meetingAccessService = new MeetingAccessService(TEST_HMAC_SECRET);
        prescriptionAccessService = new PrescriptionAccessService(TEST_HMAC_SECRET, meetingAccessService);
        prescriptionService = new PrescriptionService(
                prescriptionRepository,
                appointmentRepository,
                emailService,
                whatsAppService,
                meetingAccessService,
                prescriptionAccessService);
        prescriptionController = new PrescriptionController(
                prescriptionService,
                prescriptionPdfService,
                prescriptionAccessService,
                meetingAccessService);
        mapper = new ObjectMapper().registerModule(new JavaTimeModule());
    }

    @AfterEach
    void tearDown() {
        SecurityContextHolder.clearContext();
    }

    private void authenticateAs(String subject, String role) {
        var auth = new UsernamePasswordAuthenticationToken(
                subject,
                null,
                List.of(new SimpleGrantedAuthority("ROLE_" + role)));
        SecurityContextHolder.getContext().setAuthentication(auth);
    }

    private Doctor sampleDoctor(Long id) {
        return Doctor.builder()
                .id(id)
                .fullName("Dr. Synthetic")
                .specialization("General Medicine")
                .qualification("MBBS")
                .experience("8 years")
                .bio("Test bio")
                .imageUrl("https://example.test/doc.jpg")
                .consultationFee(400.0)
                .available(true)
                .displayOrder(1)
                .createdAt(LocalDateTime.now())
                .email("doc@example.test")
                .phone("9000000077")
                .passwordHash(FAKE_BCRYPT_HASH)
                .active(true)
                .lastLogin(LocalDateTime.now())
                .role(DoctorRole.DOCTOR)
                .isAdmin(false)
                .build();
    }

    private Appointment sampleAppointment(Long id, Long doctorId) {
        return Appointment.builder()
                .id(id)
                .appointmentId("KC-" + id)
                .doctorId(doctorId)
                .fullName("Synthetic Patient")
                .age(32)
                .phone("9000000088")
                .email("patient@example.test")
                .build();
    }

    private Prescription samplePrescription(Long id, String appointmentId, Long doctorId) {
        Prescription rx = new Prescription();
        rx.setAppointmentId(appointmentId);
        rx.setDoctorId(doctorId);
        rx.setPatientName("Synthetic Patient");
        rx.setPatientAge(32);
        rx.setDiagnosis("Test Diagnosis");
        rx.setMedicines("Test Med");
        return rx;
    }

    // =========================================================================
    // P23-CRIT-03: Doctor Data Protection Tests
    // =========================================================================

    @Test
    void doctor_publicEndpointReturnsMinimalDtoWithoutHashOrPrivatePii() throws Exception {
        Doctor doc = sampleDoctor(5L);
        when(doctorService.getActiveAvailableDoctors()).thenReturn(List.of(doc));
        DoctorController controller = new DoctorController(
                doctorService, doctorRepository, mock(FileValidationService.class), mock(SupabaseStorageService.class));

        ResponseEntity<List<PublicDoctorDTO>> resp = controller.getAvailableDoctors();
        assertEquals(HttpStatus.OK, resp.getStatusCode());

        String json = mapper.writeValueAsString(resp.getBody());
        assertFalse(json.contains(FAKE_BCRYPT_HASH));
        assertFalse(json.contains("passwordHash"));
        assertFalse(json.contains("doc@example.test"));
        assertFalse(json.contains("9000000077"));
        assertFalse(json.contains("lastLogin"));
        assertTrue(json.contains("Dr. Synthetic"));
    }

    @Test
    void doctor_adminEndpointReturnsAdminDtoWithoutPasswordHash() throws Exception {
        Doctor doc = sampleDoctor(5L);
        when(doctorService.getAllDoctors()).thenReturn(List.of(doc));
        DoctorController controller = new DoctorController(
                doctorService, doctorRepository, mock(FileValidationService.class), mock(SupabaseStorageService.class));

        ResponseEntity<List<AdminDoctorDTO>> resp = controller.getAllDoctors();
        assertEquals(HttpStatus.OK, resp.getStatusCode());

        String json = mapper.writeValueAsString(resp.getBody());
        assertFalse(json.contains(FAKE_BCRYPT_HASH));
        assertFalse(json.contains("passwordHash"));
        assertTrue(json.contains("doc@example.test"));
    }

    @Test
    void doctor_loginDtoAndEntitySerializationNeverLeakPasswordHash() throws Exception {
        Doctor doc = sampleDoctor(5L);
        String entityJson = mapper.writeValueAsString(doc);
        assertFalse(entityJson.contains(FAKE_BCRYPT_HASH));
        assertFalse(entityJson.contains("passwordHash"));

        DoctorLoginResponseDTO loginDto = new DoctorLoginResponseDTO(
                5L, "Dr. Synthetic", "doc@example.test", "9000000077",
                "General", "MBBS", "8 years", "bio", "url", 400.0, "DOCTOR", "signed.tok");
        String loginJson = mapper.writeValueAsString(loginDto);
        assertFalse(loginJson.contains("passwordHash"));
    }

    // =========================================================================
    // P23-CRIT-04: Prescription Authorization & Ownership Tests
    // =========================================================================

    @Test
    void prescription_anonymousSearchAndPdfRejectedWith401AndNoExistenceOracle() {
        ResponseEntity<?> existingSearch = prescriptionController.searchPrescription("10", null);
        ResponseEntity<?> missingSearch = prescriptionController.searchPrescription("999999", null);
        assertEquals(HttpStatus.UNAUTHORIZED, existingSearch.getStatusCode());
        assertEquals(HttpStatus.UNAUTHORIZED, missingSearch.getStatusCode());
        assertEquals(existingSearch.getBody(), missingSearch.getBody());

        ResponseEntity<?> pdfResp = prescriptionController.getPrescriptionPdf("10", null);
        assertEquals(HttpStatus.UNAUTHORIZED, pdfResp.getStatusCode());
        assertFalse(String.valueOf(pdfResp.getBody()).contains("Test Diagnosis"));

        verify(prescriptionRepository, never()).findFirstByAppointmentIdOrderByIdDesc(anyString());
        verify(prescriptionPdfService, never()).generatePrescriptionPdf(any());
    }

    @Test
    void prescription_doctorACannotReadDoctorBPrescriptionOrHistory() {
        Appointment doctorBAppt = sampleAppointment(10L, 20L);
        when(appointmentRepository.findById(10L)).thenReturn(Optional.of(doctorBAppt));

        // Authenticate as Doctor A (ID = 5)
        authenticateAs("5", "DOCTOR");

        assertEquals(HttpStatus.FORBIDDEN, prescriptionController.searchPrescription("10", null).getStatusCode());
        assertEquals(HttpStatus.FORBIDDEN, prescriptionController.getPrescription("10", null).getStatusCode());
        assertEquals(HttpStatus.FORBIDDEN, prescriptionController.getPrescriptionPdf("10", null).getStatusCode());
        assertEquals(HttpStatus.FORBIDDEN, prescriptionController.doctorHistory(20L).getStatusCode());

        verify(prescriptionRepository, never()).findFirstByAppointmentIdOrderByIdDesc(anyString());
        verify(prescriptionRepository, never()).findByDoctorIdOrderByIdDesc(20L);
    }

    @Test
    void prescription_doctorACannotCreateForDoctorBOrImpersonateDoctorB() {
        Appointment doctorBAppt = sampleAppointment(10L, 20L);
        when(appointmentRepository.findById(10L)).thenReturn(Optional.of(doctorBAppt));

        authenticateAs("5", "DOCTOR");

        // Even if Doctor A spoofs doctorId = 5 OR doctorId = 20, ownership check fails closed!
        Prescription spoofOwnId = samplePrescription(null, "10", 5L);
        assertEquals(HttpStatus.FORBIDDEN, prescriptionController.savePrescription(spoofOwnId).getStatusCode());

        Prescription spoofVictimId = samplePrescription(null, "10", 20L);
        assertEquals(HttpStatus.FORBIDDEN, prescriptionController.savePrescription(spoofVictimId).getStatusCode());

        verify(prescriptionRepository, never()).save(any());
        verify(emailService, never()).sendPrescriptionEmail(any(), any());
    }

    @Test
    void prescription_authorizedDoctorCanCreateAndReadOwnPrescription() {
        Appointment ownAppt = sampleAppointment(10L, 5L);
        Prescription savedRx = samplePrescription(1L, "10", 5L);

        when(appointmentRepository.findById(10L)).thenReturn(Optional.of(ownAppt));
        when(prescriptionRepository.save(any(Prescription.class))).thenAnswer(inv -> {
            Prescription p = inv.getArgument(0);
            assertEquals(5L, p.getDoctorId()); // Server overwrote client-supplied doctorId
            return savedRx;
        });
        when(prescriptionRepository.findFirstByAppointmentIdOrderByIdDesc("10")).thenReturn(Optional.of(savedRx));
        when(prescriptionPdfService.generatePrescriptionPdf(savedRx)).thenReturn("%PDF-1.4".getBytes());

        authenticateAs("5", "DOCTOR");

        // Client attempts passing wrong doctorId = 999 -> overwritten to authoritative doctorId = 5
        Prescription input = samplePrescription(null, "10", 999L);
        ResponseEntity<?> createResp = prescriptionController.savePrescription(input);
        assertEquals(HttpStatus.OK, createResp.getStatusCode());
        verify(emailService).sendPrescriptionEmail(eq(savedRx), anyString());
        verify(whatsAppService).sendPrescriptionReady(eq(savedRx), anyString());

        ResponseEntity<?> readResp = prescriptionController.getPrescription("10", null);
        assertEquals(HttpStatus.OK, readResp.getStatusCode());

        ResponseEntity<?> pdfResp = prescriptionController.getPrescriptionPdf("10", null);
        assertEquals(HttpStatus.OK, pdfResp.getStatusCode());
    }

    @Test
    void prescription_patientCapabilityTokenIsScopedAndBlocksCrossPurposeTokens() {
        Appointment appt = sampleAppointment(10L, 5L);
        Prescription rx = samplePrescription(1L, "10", 5L);
        when(appointmentRepository.findById(10L)).thenReturn(Optional.of(appt));
        when(prescriptionRepository.findFirstByAppointmentIdOrderByIdDesc("10")).thenReturn(Optional.of(rx));

        // Wrong appointment RX token -> 403
        String otherRxToken = prescriptionAccessService.generatePatientPrescriptionToken("99");
        assertEquals(HttpStatus.FORBIDDEN, prescriptionController.searchPrescription("10", otherRxToken).getStatusCode());

        // Meeting capability token MUST NOT work on prescription endpoint -> 403
        String meetingToken = meetingAccessService.generateToken("KC-10", "PATIENT");
        assertEquals(HttpStatus.FORBIDDEN, prescriptionController.searchPrescription("10", meetingToken).getStatusCode());

        // Tampered token -> 403
        String validRxToken = prescriptionAccessService.generatePatientPrescriptionToken("10");
        assertNotNull(validRxToken);
        assertEquals(HttpStatus.FORBIDDEN, prescriptionController.searchPrescription("10", validRxToken + "x").getStatusCode());

        // Valid RX token -> 200
        ResponseEntity<?> ok = prescriptionController.searchPrescription("10", validRxToken);
        assertEquals(HttpStatus.OK, ok.getStatusCode());
        assertEquals("Test Diagnosis", ((Prescription) ok.getBody()).getDiagnosis());
    }
}
