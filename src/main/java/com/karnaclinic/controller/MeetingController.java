package com.karnaclinic.controller;

import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.dao.PessimisticLockingFailureException;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import com.karnaclinic.dto.AppointmentSummaryDTO;
import com.karnaclinic.dto.MeetingAccessResponseDTO;
import com.karnaclinic.dto.RescheduleRequestDTO;
import com.karnaclinic.entity.Appointment;
import com.karnaclinic.service.AppointmentService;
import com.karnaclinic.service.MeetingAccessService;
import com.karnaclinic.service.MeetingService;

import lombok.RequiredArgsConstructor;

/**
 * Endpoints for authorized meeting-link retrieval, admin-only idempotent retries, and
 * ownership-checked appointment rescheduling with Google Calendar synchronization.
 */
@RestController
@RequestMapping("/api/appointments")
@RequiredArgsConstructor
public class MeetingController {

    private final AppointmentService appointmentService;
    private final MeetingAccessService meetingAccessService;
    private final MeetingService meetingService;

    /**
     * Returns the Google Meet join URL only when the caller is authorized (via {@code ROLE_ADMIN},
     * owning {@code ROLE_DOCTOR}, OR a valid appointment-scoped HMAC capability token) AND a
     * genuine {@code https://meet.google.com/...} URL exists in {@code READY} state.
     *
     * <p>Never trusts an appointment ID alone as proof of ownership.</p>
     */
    @GetMapping("/{id}/meeting")
    public ResponseEntity<?> getAuthorizedMeetingLink(
            @PathVariable Long id,
            @RequestParam(required = false) String token) {
        Appointment appointment = appointmentService.getAppointmentById(id);

        if (!meetingAccessService.isAuthorized(appointment, token)) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN)
                    .body("Unauthorized meeting access.");
        }

        if (!meetingAccessService.hasJoinableMeeting(appointment)) {
            return ResponseEntity.status(HttpStatus.CONFLICT)
                    .body(new MeetingAccessResponseDTO(
                            appointment.getAppointmentId(),
                            appointment.getMeetingProvider(),
                            appointment.getMeetingStatus(),
                            null));
        }

        return ResponseEntity.ok(new MeetingAccessResponseDTO(
                appointment.getAppointmentId(),
                appointment.getMeetingProvider(),
                appointment.getMeetingStatus(),
                appointment.getMeetingLink()));
    }

    /** Safely retries Google Meet creation (including FAILED_PERMANENT recovery) — strictly ROLE_ADMIN. */
    @PreAuthorize("hasRole('ADMIN')")
    @PostMapping("/{id}/meeting/retry")
    public ResponseEntity<?> retryMeeting(@PathVariable Long id) {
        try {
            Appointment updated = meetingService.retryMeetingByAdmin(id);
            String safeLink = meetingAccessService.hasJoinableMeeting(updated) ? updated.getMeetingLink() : null;
            return ResponseEntity.ok(new MeetingAccessResponseDTO(
                    updated.getAppointmentId(),
                    updated.getMeetingProvider(),
                    updated.getMeetingStatus(),
                    safeLink));
        } catch (IllegalStateException ex) {
            return ResponseEntity.status(HttpStatus.CONFLICT).body(ex.getMessage());
        }
    }

    /** Reschedules date/slot — restricted to admins or the appointment's owning doctor. */
    @PutMapping("/{id}/reschedule")
    public ResponseEntity<?> reschedule(
            @PathVariable Long id,
            @RequestBody RescheduleRequestDTO request) {
        Appointment existing = appointmentService.getAppointmentById(id);
        if (!meetingAccessService.isAuthenticatedOwnerOrAdmin(existing)) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN)
                    .body("Not authorized to reschedule this appointment.");
        }
        if (request == null || request.getAppointmentDate() == null
                || request.getSlot() == null || request.getSlot().isBlank()) {
            return ResponseEntity.badRequest().body("appointmentDate and slot are required.");
        }
        try {
            Appointment updated = meetingService.rescheduleMeeting(
                    id, request.getAppointmentDate(), request.getSlot().trim());
            return ResponseEntity.ok(AppointmentSummaryDTO.fromEntity(updated));
        } catch (IllegalArgumentException ex) {
            return ResponseEntity.badRequest().body(ex.getMessage());
        } catch (IllegalStateException | DataIntegrityViolationException
                | PessimisticLockingFailureException ex) {
            String message = ex instanceof PessimisticLockingFailureException
                    ? "The appointment is currently being updated by another request. Please refresh and retry."
                    : ex.getMessage();
            return ResponseEntity.status(HttpStatus.CONFLICT).body(message);
        }
    }
}
