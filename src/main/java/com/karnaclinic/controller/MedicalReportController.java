package com.karnaclinic.controller;

import org.springframework.http.CacheControl;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

import com.karnaclinic.dto.MedicalReportListResponseDTO;
import com.karnaclinic.dto.MedicalReportResponseDTO;
import com.karnaclinic.service.MedicalReportService;
import com.karnaclinic.service.MedicalReportService.CancelledAppointmentUploadException;
import com.karnaclinic.service.MedicalReportService.UnauthenticatedReportAccessException;

import lombok.RequiredArgsConstructor;

/**
 * Authorized REST endpoints for private medical reports stored in Supabase Storage
 * (P23-HIGH-01, P23-MED-06, P27R-HIGH-01, Phase 2.7.1).
 *
 * <p>Accepts authenticated {@code ROLE_ADMIN} or owning {@code ROLE_DOCTOR} Bearer tokens
 * OR the owning patient's dedicated purpose-bound capability token via the
 * {@code X-Report-Token} header (never {@code X-Meeting-Token} and never URL query
 * strings). Responses set {@code Cache-Control: no-store} and
 * {@code Referrer-Policy: no-referrer} because signed URLs are short-lived bearer links.</p>
 */
@RestController
@RequestMapping("/api/appointments/{id}/reports")
@RequiredArgsConstructor
public class MedicalReportController {

    public static final String TOKEN_HEADER = "X-Report-Token";

    private final MedicalReportService medicalReportService;

    @PostMapping
    public ResponseEntity<?> uploadReports(
            @PathVariable Long id,
            @RequestParam("files") MultipartFile[] files,
            @RequestHeader(value = TOKEN_HEADER, required = false) String reportToken) {
        try {
            MedicalReportListResponseDTO response = medicalReportService.uploadReports(id, files, reportToken);
            return noStore(HttpStatus.OK, response);
        } catch (UnauthenticatedReportAccessException ex) {
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED).body(ex.getMessage());
        } catch (AccessDeniedException ex) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN).body(ex.getMessage());
        } catch (CancelledAppointmentUploadException ex) {
            return ResponseEntity.status(HttpStatus.CONFLICT).body(ex.getMessage());
        } catch (IllegalArgumentException ex) {
            return ResponseEntity.badRequest().body(ex.getMessage());
        } catch (IllegalStateException ex) {
            return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).body(ex.getMessage());
        }
    }

    @GetMapping
    public ResponseEntity<?> listReports(
            @PathVariable Long id,
            @RequestHeader(value = TOKEN_HEADER, required = false) String reportToken) {
        try {
            MedicalReportListResponseDTO response = medicalReportService.listReportsWithSignedUrls(id, reportToken);
            return noStore(HttpStatus.OK, response);
        } catch (UnauthenticatedReportAccessException ex) {
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED).body(ex.getMessage());
        } catch (AccessDeniedException ex) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN).body(ex.getMessage());
        } catch (IllegalArgumentException ex) {
            return ResponseEntity.status(HttpStatus.NOT_FOUND).body(ex.getMessage());
        } catch (IllegalStateException ex) {
            return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).body(ex.getMessage());
        }
    }

    @GetMapping("/{reportId}/access")
    public ResponseEntity<?> refreshReportSignedUrl(
            @PathVariable Long id,
            @PathVariable String reportId,
            @RequestHeader(value = TOKEN_HEADER, required = false) String reportToken) {
        try {
            MedicalReportResponseDTO response = medicalReportService.getSignedReportAccess(id, reportId, reportToken);
            return noStore(HttpStatus.OK, response);
        } catch (UnauthenticatedReportAccessException ex) {
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED).body(ex.getMessage());
        } catch (AccessDeniedException ex) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN).body(ex.getMessage());
        } catch (IllegalArgumentException ex) {
            return ResponseEntity.status(HttpStatus.NOT_FOUND).body(ex.getMessage());
        } catch (IllegalStateException ex) {
            return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).body(ex.getMessage());
        }
    }

    /** Ad-hoc deletion is disabled pending an explicit clinic-approved retention process. */
    @DeleteMapping("/{reportId}")
    public ResponseEntity<?> deleteReport(
            @PathVariable Long id,
            @PathVariable String reportId,
            @RequestHeader(value = TOKEN_HEADER, required = false) String reportToken) {
        try {
            medicalReportService.rejectAdHocDeletion(id, reportId, reportToken);
            return ResponseEntity.status(HttpStatus.FORBIDDEN).build();
        } catch (UnauthenticatedReportAccessException ex) {
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED).body(ex.getMessage());
        } catch (AccessDeniedException ex) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN).body(ex.getMessage());
        } catch (IllegalArgumentException ex) {
            return ResponseEntity.status(HttpStatus.NOT_FOUND).body(ex.getMessage());
        } catch (UnsupportedOperationException ex) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN).body(ex.getMessage());
        }
    }

    private <T> ResponseEntity<T> noStore(HttpStatus status, T body) {
        return ResponseEntity.status(status)
                .cacheControl(CacheControl.noStore())
                .header(HttpHeaders.PRAGMA, "no-cache")
                .header("Referrer-Policy", "no-referrer")
                .body(body);
    }
}
