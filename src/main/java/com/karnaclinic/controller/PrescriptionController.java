package com.karnaclinic.controller;

import java.util.Optional;

import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import com.karnaclinic.entity.Appointment;
import com.karnaclinic.entity.Prescription;
import com.karnaclinic.service.MeetingAccessService;
import com.karnaclinic.service.PrescriptionAccessService;
import com.karnaclinic.service.PrescriptionPdfService;
import com.karnaclinic.service.PrescriptionService;

import lombok.RequiredArgsConstructor;

/**
 * REST controller for saving, retrieving, searching, and rendering prescription PDFs
 * under {@code /api/prescription}.
 *
 * <p><b>Security hardening (P23-CRIT-04):</b></p>
 * <ul>
 *   <li>All read and PDF endpoints verify authorization <b>before</b> checking whether a
 *       prescription exists — returning generic {@code 401} (missing auth/token) or
 *       {@code 403} (invalid/wrong-owner) responses to prevent existence oracles.</li>
 *   <li>Patient links use expiring, appointment-scoped {@code RX} HMAC capability tokens
 *       rather than predictable sequential integer IDs alone.</li>
 *   <li>Doctor history verifies {@code canAccessDoctor(doctorId)} so Doctor A can never
 *       read Doctor B's prescriptions.</li>
 *   <li>Creation verifies appointment ownership inside {@link PrescriptionService} and
 *       never trusts client-supplied {@code doctorId}.</li>
 * </ul>
 */
@RestController
@RequestMapping("/api/prescription")
@RequiredArgsConstructor
public class PrescriptionController {

    private final PrescriptionService prescriptionService;
    private final PrescriptionPdfService prescriptionPdfService;
    private final PrescriptionAccessService prescriptionAccessService;
    private final MeetingAccessService meetingAccessService;

    @PreAuthorize("hasAnyRole('ADMIN', 'DOCTOR')")
    @PostMapping
    public ResponseEntity<?> savePrescription(@RequestBody Prescription prescription) {
        return handleSave(prescription);
    }

    @PreAuthorize("hasAnyRole('ADMIN', 'DOCTOR')")
    @PostMapping("/save")
    public ResponseEntity<?> savePrescriptionOld(@RequestBody Prescription prescription) {
        return handleSave(prescription);
    }

    private ResponseEntity<?> handleSave(Prescription prescription) {
        try {
            return ResponseEntity.ok(prescriptionService.savePrescription(prescription));
        } catch (AccessDeniedException ex) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN).body("Access denied.");
        } catch (IllegalArgumentException ex) {
            return ResponseEntity.badRequest().body(ex.getMessage());
        }
    }

    @GetMapping("/{appointmentId}")
    public ResponseEntity<?> getPrescription(
            @PathVariable String appointmentId,
            @RequestParam(required = false) String token) {
        return handleAuthorizedRead(appointmentId, token, false);
    }

    @GetMapping("/view/{appointmentId}")
    public ResponseEntity<?> publicPrescription(
            @PathVariable String appointmentId,
            @RequestParam(required = false) String token) {
        return handleAuthorizedRead(appointmentId, token, false);
    }

    @GetMapping("/search/{appointmentId}")
    public ResponseEntity<?> searchPrescription(
            @PathVariable String appointmentId,
            @RequestParam(required = false) String token) {
        return handleAuthorizedRead(appointmentId, token, true);
    }

    @PreAuthorize("hasAnyRole('ADMIN', 'DOCTOR')")
    @GetMapping("/doctor/{doctorId}")
    public ResponseEntity<?> doctorHistory(@PathVariable Long doctorId) {
        if (!meetingAccessService.canAccessDoctor(doctorId)) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN).body("Access denied.");
        }
        return ResponseEntity.ok(prescriptionService.getDoctorPrescriptions(doctorId));
    }

    @GetMapping("/pdf/{appointmentId}")
    public ResponseEntity<?> getPrescriptionPdf(
            @PathVariable String appointmentId,
            @RequestParam(required = false) String token) {
        ResponseEntity<?> authError = checkReadAuthorization(appointmentId, token);
        if (authError != null) {
            return authError;
        }
        try {
            Prescription prescription = prescriptionService.getPrescription(appointmentId);
            byte[] pdf = prescriptionPdfService.generatePrescriptionPdf(prescription);
            return ResponseEntity.ok()
                    .header(
                            HttpHeaders.CONTENT_DISPOSITION,
                            "inline; filename=\"Karna-Clinic-Prescription-" + appointmentId + ".pdf\"")
                    .contentType(MediaType.APPLICATION_PDF)
                    .contentLength(pdf.length)
                    .body(pdf);
        } catch (IllegalStateException ex) {
            return ResponseEntity.status(HttpStatus.NOT_FOUND).body("Prescription not found.");
        }
    }

    private ResponseEntity<?> handleAuthorizedRead(String appointmentId, String token, boolean allowNull) {
        ResponseEntity<?> authError = checkReadAuthorization(appointmentId, token);
        if (authError != null) {
            return authError;
        }
        if (allowNull) {
            Prescription rx = prescriptionService.searchPrescription(appointmentId);
            if (rx == null) {
                return ResponseEntity.status(HttpStatus.NOT_FOUND).body("Prescription not found.");
            }
            return ResponseEntity.ok(rx);
        }
        try {
            return ResponseEntity.ok(prescriptionService.getPrescription(appointmentId));
        } catch (IllegalStateException ex) {
            return ResponseEntity.status(HttpStatus.NOT_FOUND).body("Prescription not found.");
        }
    }

    /**
     * Checks authorization identically regardless of whether the appointment or prescription
     * exists, preventing unauthenticated or cross-user existence enumeration.
     */
    private ResponseEntity<?> checkReadAuthorization(String appointmentId, String token) {
        boolean hasAuth = prescriptionAccessService.hasAuthenticatedUser();
        boolean hasToken = token != null && !token.isBlank();
        if (!hasAuth && !hasToken) {
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED)
                    .body("Prescription access requires authorization.");
        }
        Optional<Appointment> appointmentOpt = prescriptionService.findAppointmentForAuthorization(appointmentId);
        Appointment appointment = appointmentOpt.orElse(null);
        if (!prescriptionAccessService.canReadPrescription(appointmentId, appointment, token)) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN).body("Access denied.");
        }
        return null;
    }
}
