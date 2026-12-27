package com.karnaclinic.controller;

import java.util.Map;

import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.dao.PessimisticLockingFailureException;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import com.karnaclinic.dto.ReassignAppointmentRequestDTO;
import com.karnaclinic.exception.ResourceNotFoundException;
import com.karnaclinic.service.AppointmentReassignmentService;

import lombok.RequiredArgsConstructor;

/**
 * Admin-only endpoints for reviewing upcoming appointments of departing/inactive doctors
 * and performing explicit, auditable reassignments (Phase 3.5.12 / 3.5.14).
 *
 * <p>Mounted under {@code /api/admin/consultations}, which {@code SecurityConfig} already
 * restricts to {@code ROLE_ADMIN}.</p>
 */
@RestController
@RequestMapping("/api/admin/consultations")
@PreAuthorize("hasRole('ADMIN')")
@RequiredArgsConstructor
public class DoctorReassignmentController {

    private final AppointmentReassignmentService reassignmentService;

    @GetMapping("/doctors/{doctorId}/upcoming-appointments")
    public ResponseEntity<?> listDoctorUpcoming(@PathVariable Long doctorId) {
        try {
            return ResponseEntity.ok(reassignmentService.listAppointmentsForDoctorDeparture(doctorId));
        } catch (ResourceNotFoundException | IllegalArgumentException ex) {
            return ResponseEntity.status(HttpStatus.NOT_FOUND)
                    .body(Map.of("error", "NOT_FOUND", "message", ex.getMessage()));
        }
    }

    @GetMapping("/pending-reassignments")
    public ResponseEntity<?> listPendingReassignments() {
        return ResponseEntity.ok(reassignmentService.listPendingReassignmentsForInactiveDoctors());
    }

    @GetMapping("/appointments/{appointmentDbId}/reassignments")
    public ResponseEntity<?> getAuditHistory(@PathVariable Long appointmentDbId) {
        return ResponseEntity.ok(reassignmentService.getAuditHistory(appointmentDbId));
    }

    @PostMapping("/appointments/{appointmentDbId}/reassign")
    public ResponseEntity<?> reassignAppointment(
            @PathVariable Long appointmentDbId,
            @RequestBody ReassignAppointmentRequestDTO request,
            Authentication authentication) {
        String rawActor = authentication != null && authentication.getName() != null
                ? authentication.getName().trim()
                : "admin";
        // Normalize legacy admin_settings HMAC stamp to a readable actor label without storing the stamp.
        String actor = rawActor.startsWith("admin:") ? "admin_settings" : rawActor;
        try {
            return ResponseEntity.ok(reassignmentService.reassignAppointment(appointmentDbId, request, actor));
        } catch (ResourceNotFoundException ex) {
            return ResponseEntity.status(HttpStatus.NOT_FOUND)
                    .body(Map.of("error", "NOT_FOUND", "message", ex.getMessage()));
        } catch (IllegalArgumentException ex) {
            HttpStatus status = "Appointment not found.".equals(ex.getMessage())
                    || "Selected target doctor was not found.".equals(ex.getMessage())
                    ? HttpStatus.NOT_FOUND
                    : HttpStatus.BAD_REQUEST;
            return ResponseEntity.status(status)
                    .body(Map.of("error", status.name(), "message", ex.getMessage()));
        } catch (IllegalStateException | DataIntegrityViolationException
                | PessimisticLockingFailureException ex) {
            String message;
            if (ex instanceof DataIntegrityViolationException) {
                message = "Selected target doctor already has a booking in that time slot.";
            } else if (ex instanceof PessimisticLockingFailureException) {
                message = "The appointment is currently being updated by another request. Please refresh and retry.";
            } else {
                message = ex.getMessage();
            }
            return ResponseEntity.status(HttpStatus.CONFLICT)
                    .body(Map.of("error", "REASSIGNMENT_CONFLICT", "message", message));
        }
    }
}
