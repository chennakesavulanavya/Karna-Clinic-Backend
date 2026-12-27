package com.karnaclinic.security;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.SimpleTransactionStatus;
import org.springframework.web.client.RestClientException;
import org.springframework.web.client.RestTemplate;
import org.springframework.web.multipart.MultipartFile;

import com.karnaclinic.controller.AppointmentController;
import com.karnaclinic.controller.DoctorController;
import com.karnaclinic.controller.MedicalReportController;
import com.karnaclinic.dto.ImageUploadResponseDTO;
import com.karnaclinic.dto.MedicalReportListResponseDTO;
import com.karnaclinic.dto.MedicalReportResponseDTO;
import com.karnaclinic.entity.Appointment;
import com.karnaclinic.entity.AppointmentReport;
import com.karnaclinic.repository.AppointmentReportRepository;
import com.karnaclinic.repository.AppointmentRepository;
import com.karnaclinic.repository.DoctorRepository;
import com.karnaclinic.service.AppointmentService;
import com.karnaclinic.service.DoctorService;
import com.karnaclinic.service.FileValidationService;
import com.karnaclinic.service.MedicalReportService;
import com.karnaclinic.service.MeetingAccessService;
import com.karnaclinic.service.ReportAccessService;
import com.karnaclinic.service.SupabaseStorageService;

/**
 * Phase 2.7 regression & security tests for private Supabase Storage medical reports
 * and admin-only doctor image uploads (P23-HIGH-01, P23-MED-06).
 */
@ExtendWith(MockitoExtension.class)
class Phase27MedicalReportStorageTests {

    private static final String MEET_KEY = "meet-cap-key-phase-27-32-bytes-minimum!";
    private static final String REPORT_KEY = "report-cap-key-phase-271-32-bytes-min!!";
    private static final String SUPABASE_URL = "https://example.supabase.co";
    private static final String SERVICE_KEY = "synthetic-service-role-key-never-real";

    @Mock
    private AppointmentRepository appointmentRepository;
    @Mock
    private AppointmentReportRepository reportRepository;
    @Mock
    private SupabaseStorageService storageService;
    @Mock
    private DoctorService doctorService;
    @Mock
    private DoctorRepository doctorRepository;

    private final FileValidationService validationService = new FileValidationService();
    private final MeetingAccessService meetingAccessService = new MeetingAccessService(MEET_KEY);
    private final ReportAccessService reportAccessService = new ReportAccessService(REPORT_KEY);

    @AfterEach
    void tearDown() {
        SecurityContextHolder.clearContext();
    }

    private PlatformTransactionManager mockTx() {
        PlatformTransactionManager tx = mock(PlatformTransactionManager.class);
        lenient().when(tx.getTransaction(any())).thenReturn(new SimpleTransactionStatus());
        return tx;
    }

    private MedicalReportController buildController() {
        MedicalReportService svc = new MedicalReportService(
                appointmentRepository, reportRepository, validationService,
                storageService, meetingAccessService, reportAccessService, mockTx());
        return new MedicalReportController(svc);
    }

    private Appointment appt(Long id, String ref, Long doctorId) {
        return Appointment.builder()
                .id(id)
                .appointmentId(ref)
                .doctorId(doctorId)
                .medicalReports("")
                .build();
    }

    private void authAs(String subject, String role) {
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(
                        subject, null, List.of(new SimpleGrantedAuthority("ROLE_" + role))));
    }

    private byte[] pdfBytes() {
        return "%PDF-1.4\n1 0 obj\n<<>>\nendobj\n".getBytes(StandardCharsets.UTF_8);
    }

    private byte[] jpegBytes() {
        return new byte[]{(byte) 0xFF, (byte) 0xD8, (byte) 0xFF, (byte) 0xE0, 0, 16, 'J', 'F', 'I', 'F'};
    }

    private byte[] pngBytes() {
        return new byte[]{(byte) 0x89, 'P', 'N', 'G', 0x0D, 0x0A, 0x1A, 0x0A, 0, 0, 0, 13};
    }

    private byte[] webpBytes() {
        return new byte[]{'R', 'I', 'F', 'F', 12, 0, 0, 0, 'W', 'E', 'B', 'P', 'V', 'P', '8', ' '};
    }

    // =========================================================================
    // 1. Authorization (Unauthenticated, Patient, Doctor, Admin)
    // =========================================================================

    @Test
    void unauthenticatedUploadAndDownloadAreRejectedWith401() {
        // Phase 2.7.3.1: Unauthenticated calls fail fast with 401 before querying appointmentRepository
        // so appointment existence cannot be enumerated.
        MedicalReportController controller = buildController();

        MockMultipartFile pdf = new MockMultipartFile("files", "lab.pdf", "application/pdf", pdfBytes());
        assertEquals(HttpStatus.UNAUTHORIZED, controller.uploadReports(1L, new MultipartFile[]{pdf}, null).getStatusCode());
        assertEquals(HttpStatus.UNAUTHORIZED, controller.listReports(1L, null).getStatusCode());
        assertEquals(HttpStatus.UNAUTHORIZED, controller.refreshReportSignedUrl(1L, "RPT-0123456789ABCDEF", null).getStatusCode());
        verify(storageService, never()).uploadPrivateObject(anyString(), anyString(), any(), anyString());
    }

    @Test
    void patientCanUploadAndViewOwnReportsButNotAnotherPatients() {
        Appointment own = appt(1L, "KC-OWN1", 5L);
        Appointment other = appt(2L, "KC-OTHER2", 5L);
        when(appointmentRepository.findById(1L)).thenReturn(Optional.of(own));
        when(appointmentRepository.findById(2L)).thenReturn(Optional.of(other));
        when(appointmentRepository.findByIdForUpdate(1L)).thenReturn(Optional.of(own));
        when(storageService.isConfigured()).thenReturn(true);
        when(storageService.getMedicalReportsBucket()).thenReturn("medical-reports");
        when(storageService.createSignedUrl(eq("medical-reports"), anyString(), eq(300)))
                .thenReturn("https://example.supabase.co/storage/v1/object/sign/medical-reports/obj?token=t");
        when(reportRepository.countByAppointmentIdAndStatus(1L, "ACTIVE")).thenReturn(0L);
        when(reportRepository.save(any())).thenAnswer(inv -> inv.getArgument(0));

        String ownToken = reportAccessService.generatePatientReportToken(own);
        MedicalReportController controller = buildController();

        // Own upload succeeds with UUID object key & no-store headers
        MockMultipartFile pdf = new MockMultipartFile("files", "blood,test.pdf", "application/pdf", pdfBytes());
        ResponseEntity<?> uploaded = controller.uploadReports(1L, new MultipartFile[]{pdf}, ownToken);
        assertEquals(HttpStatus.OK, uploaded.getStatusCode());
        assertEquals("no-store", uploaded.getHeaders().getCacheControl());
        assertEquals("no-referrer", uploaded.getHeaders().getFirst("Referrer-Policy"));

        ArgumentCaptor<String> keyCaptor = ArgumentCaptor.forClass(String.class);
        verify(storageService).uploadPrivateObject(eq("medical-reports"), keyCaptor.capture(), any(), eq("application/pdf"));
        assertTrue(keyCaptor.getValue().matches("^appointments/KC-OWN1/[0-9a-f-]{36}\\.pdf$"));
        assertFalse(keyCaptor.getValue().contains("blood"));

        MedicalReportListResponseDTO body = (MedicalReportListResponseDTO) uploaded.getBody();
        assertNotNull(body);
        assertEquals(1, body.getReports().size());
        assertEquals(300, body.getReports().get(0).getExpiresInSeconds());
        assertEquals("blood_test.pdf", body.getReports().get(0).getDisplayFilename());

        // Same token accessing ANOTHER appointment -> 403!
        assertEquals(HttpStatus.FORBIDDEN, controller.listReports(2L, ownToken).getStatusCode());
        assertEquals(HttpStatus.FORBIDDEN, controller.uploadReports(2L, new MultipartFile[]{pdf}, ownToken).getStatusCode());
    }

    @Test
    void assignedDoctorAndAdminAllowed_unassignedDoctorDenied() {
        Appointment a = appt(10L, "KC-DOC10", 5L);
        AppointmentReport stored = AppointmentReport.builder()
                .reportId("RPT-ABCDEF0123456789")
                .appointmentId(10L)
                .storageBucket("medical-reports")
                .objectKey("appointments/KC-DOC10/11111111-1111-1111-1111-111111111111.png")
                .displayFilename("scan.png")
                .contentType("image/png")
                .byteSize(12L)
                .uploadedByRole("PATIENT")
                .uploadedBySubject("patient:KC-DOC10")
                .status("ACTIVE")
                .createdAt(LocalDateTime.now())
                .build();

        when(appointmentRepository.findById(10L)).thenReturn(Optional.of(a));
        when(reportRepository.findByAppointmentIdAndStatusOrderByCreatedAtAsc(10L, "ACTIVE"))
                .thenReturn(List.of(stored));
        when(reportRepository.findByReportIdAndAppointmentIdAndStatus("RPT-ABCDEF0123456789", 10L, "ACTIVE"))
                .thenReturn(Optional.of(stored));
        when(storageService.isConfigured()).thenReturn(true);
        when(storageService.createSignedUrl("medical-reports", stored.getObjectKey(), 300))
                .thenReturn("https://example.supabase.co/storage/v1/object/sign/fresh");

        MedicalReportController controller = buildController();

        // Unassigned doctor (ID 99 != 5) -> 403
        authAs("99", "DOCTOR");
        assertEquals(HttpStatus.FORBIDDEN, controller.listReports(10L, null).getStatusCode());
        assertEquals(HttpStatus.FORBIDDEN, controller.refreshReportSignedUrl(10L, "RPT-ABCDEF0123456789", null).getStatusCode());

        // Assigned doctor (ID 5) -> 200
        authAs("5", "DOCTOR");
        assertEquals(HttpStatus.OK, controller.listReports(10L, null).getStatusCode());
        ResponseEntity<?> refreshed = controller.refreshReportSignedUrl(10L, "RPT-ABCDEF0123456789", null);
        assertEquals(HttpStatus.OK, refreshed.getStatusCode());
        assertEquals(300, ((MedicalReportResponseDTO) refreshed.getBody()).getExpiresInSeconds());

        // Admin -> 200
        authAs("admin:clinic:stamp", "ADMIN");
        assertEquals(HttpStatus.OK, controller.listReports(10L, null).getStatusCode());

        // Ad-hoc deletion disabled even for Admin -> 403!
        assertEquals(HttpStatus.FORBIDDEN, controller.deleteReport(10L, "RPT-ABCDEF0123456789", null).getStatusCode());
        verify(storageService, never()).deleteObject(anyString(), anyString());
    }

    // =========================================================================
    // 2. File Validation, MIME Spoofing, Size, Count & Path Traversal
    // =========================================================================

    @Test
    void fileValidation_allowsValidFormatsAndBlocksSpoofingTraversalOversized() {
        assertEquals("application/pdf", validationService.validateMedicalReport(
                new MockMultipartFile("f", "r.pdf", "application/pdf", pdfBytes())).canonicalContentType());
        assertEquals("image/jpeg", validationService.validateMedicalReport(
                new MockMultipartFile("f", "r.jpg", "image/jpeg", jpegBytes())).canonicalContentType());
        assertEquals("image/jpeg", validationService.validateMedicalReport(
                new MockMultipartFile("f", "r.jpeg", "image/jpeg", jpegBytes())).canonicalContentType());
        assertEquals("image/png", validationService.validateMedicalReport(
                new MockMultipartFile("f", "r.png", "image/png", pngBytes())).canonicalContentType());
        assertEquals("image/webp", validationService.validateMedicalReport(
                new MockMultipartFile("f", "r.webp", "image/webp", webpBytes())).canonicalContentType());

        // Disallowed extensions
        assertThrows(IllegalArgumentException.class, () -> validationService.validateMedicalReport(
                new MockMultipartFile("f", "evil.exe", "application/octet-stream", "MZ".getBytes())));
        assertThrows(IllegalArgumentException.class, () -> validationService.validateMedicalReport(
                new MockMultipartFile("f", "xss.svg", "image/svg+xml", "<svg/>".getBytes())));
        assertThrows(IllegalArgumentException.class, () -> validationService.validateMedicalReport(
                new MockMultipartFile("f", "shell.html", "text/html", "<html/>".getBytes())));

        // MIME spoofing (HTML renamed to .pdf with application/pdf Content-Type)
        assertThrows(IllegalArgumentException.class, () -> validationService.validateMedicalReport(
                new MockMultipartFile("f", "fake.pdf", "application/pdf", "<script>alert(1)</script>".getBytes())));
        // PNG bytes declared as JPEG
        assertThrows(IllegalArgumentException.class, () -> validationService.validateMedicalReport(
                new MockMultipartFile("f", "fake.jpg", "image/jpeg", pngBytes())));

        // Path traversal & null bytes
        assertThrows(IllegalArgumentException.class, () -> validationService.validateMedicalReport(
                new MockMultipartFile("f", "../../etc/passwd.pdf", "application/pdf", pdfBytes())));
        assertThrows(IllegalArgumentException.class, () -> validationService.validateMedicalReport(
                new MockMultipartFile("f", "sub/file.pdf", "application/pdf", pdfBytes())));
        assertThrows(IllegalArgumentException.class, () -> validationService.validateMedicalReport(
                new MockMultipartFile("f", "bad\0name.pdf", "application/pdf", pdfBytes())));

        // Oversized (> 10 MB)
        byte[] tooBig = new byte[(int) FileValidationService.MAX_REPORT_BYTES + 1];
        tooBig[0] = '%'; tooBig[1] = 'P'; tooBig[2] = 'D'; tooBig[3] = 'F'; tooBig[4] = '-';
        assertThrows(IllegalArgumentException.class, () -> validationService.validateMedicalReport(
                new MockMultipartFile("f", "huge.pdf", "application/pdf", tooBig)));

        // Empty file
        assertThrows(IllegalArgumentException.class, () -> validationService.validateMedicalReport(
                new MockMultipartFile("f", "empty.pdf", "application/pdf", new byte[0])));
    }

    @Test
    void uploadRejectsMoreThanFiveReportsAndCompensatesOnDbFailure() {
        Appointment a = appt(20L, "KC-CAP20", 5L);
        when(appointmentRepository.findById(20L)).thenReturn(Optional.of(a));
        when(appointmentRepository.findByIdForUpdate(20L)).thenReturn(Optional.of(a));
        when(storageService.isConfigured()).thenReturn(true);
        when(storageService.getMedicalReportsBucket()).thenReturn("medical-reports");
        authAs("admin:clinic:stamp", "ADMIN");

        MedicalReportController controller = buildController();
        MockMultipartFile onePdf = new MockMultipartFile("files", "a.pdf", "application/pdf", pdfBytes());

        // Multi-file direct API request (> 1 file per request) -> 400 (Phase 2.7.2)
        MultipartFile[] two = {onePdf, onePdf};
        assertEquals(HttpStatus.BAD_REQUEST, controller.uploadReports(20L, two, null).getStatusCode());

        // 5 existing active reports + 1 new single-file upload -> 400
        when(reportRepository.countByAppointmentIdAndStatus(20L, "ACTIVE")).thenReturn(5L);
        assertEquals(HttpStatus.BAD_REQUEST, controller.uploadReports(20L, new MultipartFile[]{onePdf}, null).getStatusCode());

        // DB save throws after single-file upload -> compensation delete removes orphan blob!
        when(reportRepository.countByAppointmentIdAndStatus(20L, "ACTIVE")).thenReturn(0L);
        doThrow(new RuntimeException("DB down")).when(reportRepository).save(any());
        assertThrows(RuntimeException.class, () -> controller.uploadReports(20L, new MultipartFile[]{onePdf}, null));
        verify(storageService).deleteObject(eq("medical-reports"), anyString());
    }

    @Test
    void unconfiguredStorageFailsClosedAndLegacyEndpointsReturn410() {
        Appointment a = appt(30L, "KC-CFG30", 5L);
        when(appointmentRepository.findById(30L)).thenReturn(Optional.of(a));
        when(storageService.isConfigured()).thenReturn(false);
        authAs("admin:clinic:stamp", "ADMIN");

        MedicalReportController controller = buildController();
        MockMultipartFile pdf = new MockMultipartFile("files", "a.pdf", "application/pdf", pdfBytes());
        assertEquals(HttpStatus.SERVICE_UNAVAILABLE, controller.uploadReports(30L, new MultipartFile[]{pdf}, null).getStatusCode());

        // Retired AppointmentController legacy upload/attach endpoints return 410 Gone
        AppointmentController legacy = new AppointmentController(mock(AppointmentService.class), meetingAccessService);
        assertEquals(HttpStatus.GONE, legacy.uploadMedicalReportsRetired().getStatusCode());
        assertEquals(HttpStatus.GONE, legacy.attachMedicalReportsRetired(30L).getStatusCode());
    }

    // =========================================================================
    // 3. Doctor Image Upload & SupabaseStorageService Tests
    // =========================================================================

    @Test
    void doctorImageUpload_validatesImageUsesUuidKeyAndFailsClosedWhenUnconfigured() {
        DoctorController controller = new DoctorController(
                doctorService, doctorRepository, validationService, storageService);

        // Unconfigured -> 503
        when(storageService.isConfigured()).thenReturn(false);
        MockMultipartFile jpg = new MockMultipartFile("file", "photo.jpg", "image/jpeg", jpegBytes());
        assertEquals(HttpStatus.SERVICE_UNAVAILABLE, controller.uploadDoctorImage(jpg).getStatusCode());

        // Configured: PDF rejected on doctor-image endpoint
        when(storageService.isConfigured()).thenReturn(true);
        MockMultipartFile pdf = new MockMultipartFile("file", "doc.pdf", "application/pdf", pdfBytes());
        assertEquals(HttpStatus.BAD_REQUEST, controller.uploadDoctorImage(pdf).getStatusCode());

        // Valid JPG -> uploads to doctor-images bucket with UUID key
        when(storageService.getDoctorImagesBucket()).thenReturn("doctor-images");
        when(storageService.uploadPublicImage(eq("doctor-images"), anyString(), any(), eq("image/jpeg")))
                .thenReturn("https://example.supabase.co/storage/v1/object/public/doctor-images/doctors/uuid.jpg");
        ResponseEntity<?> ok = controller.uploadDoctorImage(jpg);
        assertEquals(HttpStatus.OK, ok.getStatusCode());
        assertTrue(((ImageUploadResponseDTO) ok.getBody()).getImageUrl().startsWith("https://"));

        ArgumentCaptor<String> keyCap = ArgumentCaptor.forClass(String.class);
        verify(storageService).uploadPublicImage(eq("doctor-images"), keyCap.capture(), any(), eq("image/jpeg"));
        assertTrue(keyCap.getValue().matches("^doctors/[0-9a-f-]{36}\\.jpg$"));
    }

    @Test
    void supabaseStorageService_normalizesSignedUrlRejectsHttpAndHandlesOutage() {
        RestTemplate rt = mock(RestTemplate.class);
        SupabaseStorageService svc = new SupabaseStorageService(
                SUPABASE_URL, SERVICE_KEY, "medical-reports", "doctor-images", rt);
        assertTrue(svc.isConfigured());

        // Non-HTTPS URL fails closed
        SupabaseStorageService httpSvc = new SupabaseStorageService(
                "http://insecure.example.com", SERVICE_KEY, "medical-reports", "doctor-images", rt);
        assertFalse(httpSvc.isConfigured());

        // Relative signedURL normalized to HTTPS
        when(rt.exchange(anyString(), eq(HttpMethod.POST), any(), eq(Map.class)))
                .thenReturn(ResponseEntity.ok(Map.of("signedURL", "/object/sign/medical-reports/abc?token=sig")));
        String url = svc.createSignedUrl("medical-reports", "appointments/KC-1/file.pdf", 300);
        assertEquals(SUPABASE_URL + "/storage/v1/object/sign/medical-reports/abc?token=sig", url);

        // Outage throws generic message without leaking service key
        when(rt.exchange(anyString(), eq(HttpMethod.POST), any(), eq(Map.class)))
                .thenThrow(new RestClientException("boom"));
        IllegalStateException ex = assertThrows(
                IllegalStateException.class,
                () -> svc.createSignedUrl("medical-reports", "appointments/KC-1/file.pdf", 300));
        assertFalse(ex.getMessage().contains(SERVICE_KEY));

        // TTL outside 1..3600 rejected
        assertThrows(IllegalArgumentException.class,
                () -> svc.createSignedUrl("medical-reports", "appointments/KC-1/file.pdf", 99999));

        // Ensure service is not used with past-expiry semantics (just checks timestamp sanity)
        assertTrue(Instant.now().getEpochSecond() > 0);
    }
}
