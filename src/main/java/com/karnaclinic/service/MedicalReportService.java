package com.karnaclinic.service;

import java.time.Clock;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.multipart.MultipartFile;

import com.karnaclinic.dto.MedicalReportListResponseDTO;
import com.karnaclinic.dto.MedicalReportResponseDTO;
import com.karnaclinic.entity.Appointment;
import com.karnaclinic.entity.AppointmentReport;
import com.karnaclinic.repository.AppointmentReportRepository;
import com.karnaclinic.repository.AppointmentRepository;
import com.karnaclinic.service.FileValidationService.ValidatedFile;

/**
 * Coordinates authorization, validation, private Supabase Storage persistence, metadata
 * tracking ({@code appointment_reports}), and short-lived signed URL generation (300 s)
 * for medical reports (P23-HIGH-01, P23-MED-06, Phase 2.7).
 *
 * <p><b>Key security guarantees:</b></p>
 * <ul>
 *   <li>Only {@code ROLE_ADMIN}, the appointment's assigned {@code ROLE_DOCTOR}, or the
 *       owning patient holding a valid appointment-scoped capability token may upload,
 *       list, or generate signed URLs for reports.</li>
 *   <li>Uploader role and identity are derived strictly from verified server auth context.</li>
 *   <li>External Supabase HTTP calls execute strictly outside database row locks.</li>
 *   <li>On DB failure or concurrent 5-file cap breach, newly uploaded uncommitted blobs
 *       are cleaned up via compensation delete. Committed reports are <b>never</b>
 *       auto-deleted.</li>
 * </ul>
 */
@Service
public class MedicalReportService {

    public static final int SIGNED_URL_TTL_SECONDS = 300; // 5 minutes
    private static final Logger log = LoggerFactory.getLogger(MedicalReportService.class);

    private final AppointmentRepository appointmentRepository;
    private final AppointmentReportRepository reportRepository;
    private final FileValidationService fileValidationService;
    private final SupabaseStorageService storageService;
    private final MeetingAccessService meetingAccessService;
    private final ReportAccessService reportAccessService;
    private final PlatformTransactionManager transactionManager;
    private final Clock clock;

    @Autowired
    public MedicalReportService(
            AppointmentRepository appointmentRepository,
            AppointmentReportRepository reportRepository,
            FileValidationService fileValidationService,
            SupabaseStorageService storageService,
            MeetingAccessService meetingAccessService,
            ReportAccessService reportAccessService,
            PlatformTransactionManager transactionManager) {
        this(
                appointmentRepository,
                reportRepository,
                fileValidationService,
                storageService,
                meetingAccessService,
                reportAccessService,
                transactionManager,
                Clock.systemUTC());
    }

    public MedicalReportService(
            AppointmentRepository appointmentRepository,
            AppointmentReportRepository reportRepository,
            FileValidationService fileValidationService,
            SupabaseStorageService storageService,
            MeetingAccessService meetingAccessService,
            ReportAccessService reportAccessService,
            PlatformTransactionManager transactionManager,
            Clock clock) {
        this.appointmentRepository = appointmentRepository;
        this.reportRepository = reportRepository;
        this.fileValidationService = fileValidationService;
        this.storageService = storageService;
        this.meetingAccessService = meetingAccessService;
        this.reportAccessService = reportAccessService;
        this.transactionManager = transactionManager;
        this.clock = clock != null ? clock : Clock.systemUTC();
    }

    /** Verified caller identity resolved strictly on the server. */
    public record AuthorizedCaller(String role, String subject) {}

    /** Exception indicating missing authentication credentials (maps to HTTP 401). */
    public static final class UnauthenticatedReportAccessException extends RuntimeException {
        public UnauthenticatedReportAccessException(String message) {
            super(message);
        }
    }

    /** Exception indicating uploads are blocked for a cancelled appointment (maps to HTTP 409). */
    public static final class CancelledAppointmentUploadException extends RuntimeException {
        public CancelledAppointmentUploadException(String message) {
            super(message);
        }
    }

    /**
     * Resolves and verifies appointment-level access for Admin, assigned Doctor, or
     * owning Patient holding a dedicated {@code X-Report-Token} ({@code RPT} purpose).
     * Never accepts Google Meet tokens. Fails closed with {@code 401} when unauthenticated
     * and {@code 403} when unauthorized or mismatched.
     */
    public AuthorizedCaller authorizeAppointmentAccess(Appointment appointment, String reportToken) {
        if (appointment == null) {
            throw new IllegalArgumentException("Appointment not found.");
        }

        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        boolean hasAuthenticatedPrincipal = auth != null
                && auth.isAuthenticated()
                && !"anonymousUser".equals(auth.getPrincipal());

        if (meetingAccessService.isAuthenticatedAdmin()) {
            return new AuthorizedCaller("ADMIN", auth.getName());
        }
        if (meetingAccessService.isAuthenticatedOwnerOrAdmin(appointment)) {
            return new AuthorizedCaller("DOCTOR", auth.getName());
        }
        if (reportToken != null && !reportToken.isBlank()) {
            if (reportAccessService.verifyPatientReportToken(reportToken, appointment)) {
                return new AuthorizedCaller("PATIENT", "patient:" + appointment.getAppointmentId());
            }
            throw new AccessDeniedException("Not authorized to access reports for this appointment.");
        }
        if (hasAuthenticatedPrincipal) {
            throw new AccessDeniedException("Not authorized to access reports for this appointment.");
        }
        throw new UnauthenticatedReportAccessException("Authentication required to access medical reports.");
    }

    /**
     * Loads the target appointment while preventing appointment ID enumeration by
     * unauthenticated callers, invalid/expired/malformed token holders, and non-admin
     * doctors (Phase 2.7.3.1, Finding 2).
     *
     * <ul>
     *   <li>No Bearer principal and no {@code X-Report-Token} -&gt; {@code 401} without DB lookup.</li>
     *   <li>Unknown appointment for non-admin callers -&gt; {@code 403} (identical to invalid token).</li>
     *   <li>Only {@code ROLE_ADMIN} receives {@code 404} for a missing appointment.</li>
     * </ul>
     */
    private Appointment loadAppointmentForAccess(Long appointmentDbId, String reportToken) {
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        boolean hasAuthenticatedPrincipal = auth != null
                && auth.isAuthenticated()
                && !"anonymousUser".equals(auth.getPrincipal());
        boolean hasReportToken = reportToken != null && !reportToken.isBlank();

        if (!hasAuthenticatedPrincipal && !hasReportToken) {
            throw new UnauthenticatedReportAccessException("Authentication required to access medical reports.");
        }

        Optional<Appointment> appointmentOpt = appointmentRepository.findById(appointmentDbId);
        if (appointmentOpt.isEmpty()) {
            if (meetingAccessService.isAuthenticatedAdmin()) {
                throw new IllegalArgumentException("Appointment not found.");
            }
            throw new AccessDeniedException("Not authorized to access reports for this appointment.");
        }
        return appointmentOpt.get();
    }

    /**
     * Validates, uploads to private Supabase Storage, and records metadata for up to 5
     * medical reports per appointment with concurrency-safe count enforcement.
     */
    public MedicalReportListResponseDTO uploadReports(
            Long appointmentDbId,
            MultipartFile[] files,
            String patientToken) {

        Appointment appointment = loadAppointmentForAccess(appointmentDbId, patientToken);
        AuthorizedCaller caller = authorizeAppointmentAccess(appointment, patientToken);

        // Policy (P27R-LOW-02): Cancelled appointments do not accept new report uploads.
        // Existing historical reports remain viewable via authorized GET endpoints.
        if ("CANCELLED".equalsIgnoreCase(appointment.getStatus())) {
            throw new CancelledAppointmentUploadException(
                    "New medical reports cannot be uploaded to a cancelled appointment.");
        }

        if (files == null || files.length == 0) {
            throw new IllegalArgumentException("At least one medical report file is required.");
        }
        // Strictly enforce ONE file per HTTP request on the backend (Phase 2.7.2 / Finding 2)
        // so direct API clients cannot buffer multiple 10 MB byte arrays in heap simultaneously.
        if (files.length > 1) {
            throw new IllegalArgumentException("Only one medical report file may be uploaded per request.");
        }

        // Fail closed before validating/uploading if private storage is not configured.
        if (!storageService.isConfigured()) {
            throw new IllegalStateException("Private medical report storage is not configured.");
        }

        // Pre-check existing active count before pushing bytes to Supabase.
        long existingCount = reportRepository.countByAppointmentIdAndStatus(
                appointment.getId(), AppointmentReport.STATUS_ACTIVE);
        if (existingCount >= FileValidationService.MAX_REPORTS_PER_APPOINTMENT) {
            throw new IllegalArgumentException(
                    "Maximum " + FileValidationService.MAX_REPORTS_PER_APPOINTMENT
                            + " medical reports are allowed per appointment.");
        }

        // Validate the single file (extension + declared MIME + magic bytes + 10 MB cap)
        // without retaining multiple byte arrays in heap.
        ValidatedFile validatedFile = fileValidationService.validateMedicalReport(files[0]);

        String bucket = storageService.getMedicalReportsBucket();
        String objectKey = fileValidationService.buildMedicalReportObjectKey(
                appointment.getAppointmentId(), validatedFile.extension());

        // External Storage upload runs strictly OUTSIDE database locks.
        storageService.uploadPrivateObject(
                bucket, objectKey, validatedFile.bytes(), validatedFile.canonicalContentType());

        AppointmentReport pendingMetadata = AppointmentReport.builder()
                .reportId("RPT-" + UUID.randomUUID().toString()
                        .replace("-", "").substring(0, 16).toUpperCase())
                .appointmentId(appointment.getId())
                .storageBucket(bucket)
                .objectKey(objectKey)
                .displayFilename(validatedFile.displayFilename())
                .contentType(validatedFile.canonicalContentType())
                .byteSize(validatedFile.byteSize())
                .sha256Checksum(validatedFile.sha256Hex())
                .uploadedByRole(caller.role())
                .uploadedBySubject(caller.subject())
                .status(AppointmentReport.STATUS_ACTIVE)
                .createdAt(LocalDateTime.now(clock.withZone(ZoneOffset.UTC)))
                .build();

        // Lock appointment row briefly to enforce CANCELLED guard and 5-report cap atomically.
        TransactionTemplate tx = new TransactionTemplate(transactionManager);
        AppointmentReport savedReport;
        try {
            savedReport = tx.execute(status -> {
                Appointment locked = appointmentRepository.findByIdForUpdate(appointment.getId())
                        .orElseThrow(() -> new IllegalArgumentException("Appointment not found."));
                if ("CANCELLED".equalsIgnoreCase(locked.getStatus())) {
                    throw new CancelledAppointmentUploadException(
                            "New medical reports cannot be uploaded to a cancelled appointment.");
                }
                long currentCount = reportRepository.countByAppointmentIdAndStatus(
                        appointment.getId(), AppointmentReport.STATUS_ACTIVE);
                if (currentCount >= FileValidationService.MAX_REPORTS_PER_APPOINTMENT) {
                    throw new IllegalArgumentException(
                            "Maximum " + FileValidationService.MAX_REPORTS_PER_APPOINTMENT
                                    + " medical reports are allowed per appointment.");
                }
                return reportRepository.save(pendingMetadata);
            });
        } catch (RuntimeException ex) {
            compensateUncommittedUploads(bucket, List.of(objectKey));
            throw ex;
        }

        log.info(
                "Medical report uploaded: appointmentId={}, role={}",
                appointment.getAppointmentId(),
                caller.role());

        // Post-commit signing failure MUST NOT turn a persisted upload into HTTP 503
        // (which would trigger duplicate retries) or delete the committed object (P27R-MED-02).
        List<MedicalReportResponseDTO> dtos = List.of(toResponseDtoWithFallback(savedReport));

        return buildListResponse(appointment, dtos);
    }

    /** Lists all active medical reports for an appointment with fresh 300-second signed URLs. */
    public MedicalReportListResponseDTO listReportsWithSignedUrls(Long appointmentDbId, String patientToken) {
        Appointment appointment = loadAppointmentForAccess(appointmentDbId, patientToken);
        authorizeAppointmentAccess(appointment, patientToken);

        List<AppointmentReport> reports = reportRepository
                .findByAppointmentIdAndStatusOrderByCreatedAtAsc(
                        appointment.getId(), AppointmentReport.STATUS_ACTIVE);

        List<MedicalReportResponseDTO> dtos = new ArrayList<>(reports.size());
        for (AppointmentReport report : reports) {
            if (!storageService.isConfigured()) {
                dtos.add(toMetadataOnlyDto(report));
            } else {
                dtos.add(toResponseDtoWithFallback(report));
            }
        }
        return buildListResponse(appointment, dtos);
    }

    /** Refreshes a single authorized report's 300-second signed URL after checking ownership. */
    public MedicalReportResponseDTO getSignedReportAccess(
            Long appointmentDbId,
            String reportId,
            String patientToken) {
        if (!FileValidationService.isSafeReportId(reportId)) {
            throw new IllegalArgumentException("Invalid report identifier.");
        }
        Appointment appointment = loadAppointmentForAccess(appointmentDbId, patientToken);
        authorizeAppointmentAccess(appointment, patientToken);

        AppointmentReport report = reportRepository
                .findByReportIdAndAppointmentIdAndStatus(
                        reportId, appointment.getId(), AppointmentReport.STATUS_ACTIVE)
                .orElseThrow(() -> new IllegalArgumentException("Medical report not found."));

        if (!storageService.isConfigured()) {
            throw new IllegalStateException("Private medical report storage is not configured.");
        }
        return toResponseDtoWithSignedUrl(report);
    }

    /**
     * Explicit policy guard: medical reports are never automatically or ad-hoc deleted via API.
     * Any deletion or retention change requires a documented clinic-approved process.
     */
    public void rejectAdHocDeletion(Long appointmentDbId, String reportId, String patientToken) {
        Appointment appointment = loadAppointmentForAccess(appointmentDbId, patientToken);
        authorizeAppointmentAccess(appointment, patientToken);
        throw new UnsupportedOperationException(
                "Medical report deletion is disabled. Use the clinic-approved retention process.");
    }

    private MedicalReportResponseDTO toResponseDtoWithFallback(AppointmentReport report) {
        try {
            return toResponseDtoWithSignedUrl(report);
        } catch (RuntimeException ex) {
            log.warn(
                    "Report signed URL generation temporarily unavailable: reportId={}, errorType={}",
                    report.getReportId(),
                    ex.getClass().getSimpleName());
            return toMetadataOnlyDto(report);
        }
    }

    private MedicalReportResponseDTO toMetadataOnlyDto(AppointmentReport report) {
        return MedicalReportResponseDTO.builder()
                .reportId(report.getReportId())
                .displayFilename(report.getDisplayFilename())
                .contentType(report.getContentType())
                .byteSize(report.getByteSize())
                .uploadedByRole(report.getUploadedByRole())
                .createdAt(report.getCreatedAt())
                .signedUrl(null)
                .expiresInSeconds(0)
                .build();
    }

    private MedicalReportResponseDTO toResponseDtoWithSignedUrl(AppointmentReport report) {
        String signedUrl = storageService.createSignedUrl(
                report.getStorageBucket(),
                report.getObjectKey(),
                SIGNED_URL_TTL_SECONDS);
        return MedicalReportResponseDTO.builder()
                .reportId(report.getReportId())
                .displayFilename(report.getDisplayFilename())
                .contentType(report.getContentType())
                .byteSize(report.getByteSize())
                .uploadedByRole(report.getUploadedByRole())
                .createdAt(report.getCreatedAt())
                .signedUrl(signedUrl)
                .expiresInSeconds(SIGNED_URL_TTL_SECONDS)
                .build();
    }

    private MedicalReportListResponseDTO buildListResponse(
            Appointment appointment,
            List<MedicalReportResponseDTO> dtos) {
        boolean hasLegacy = appointment.getMedicalReports() != null
                && !appointment.getMedicalReports().isBlank();
        String legacyNote = hasLegacy
                ? "Legacy report references exist from before private cloud storage migration and may be unavailable until reviewed by clinic administration."
                : null;
        return MedicalReportListResponseDTO.builder()
                .appointmentId(appointment.getAppointmentId())
                .reports(dtos)
                .legacyReportsAvailable(hasLegacy)
                .legacyNote(legacyNote)
                .build();
    }

    private void compensateUncommittedUploads(String bucket, List<String> uploadedKeys) {
        for (String key : uploadedKeys) {
            storageService.deleteObject(bucket, key);
        }
    }
}
