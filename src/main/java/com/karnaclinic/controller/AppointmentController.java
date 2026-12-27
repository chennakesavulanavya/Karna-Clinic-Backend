package com.karnaclinic.controller;

import java.time.LocalDate;
import java.util.List;

import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import jakarta.validation.Valid;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import com.karnaclinic.dto.AppointmentCreateRequestDTO;
import com.karnaclinic.dto.AppointmentStatsDTO;
import com.karnaclinic.dto.AppointmentSummaryDTO;
import com.karnaclinic.dto.DoctorDashboardDTO;
import com.karnaclinic.entity.Appointment;
import com.karnaclinic.service.AppointmentService;
import com.karnaclinic.service.MeetingAccessService;

import lombok.RequiredArgsConstructor;

/**
 * REST controller for appointment booking, slot availability, status updates,
 * admin dashboard metrics, doctor consultation actions, and medical report uploads.
 *
 * <p><b>Security updates (Phase 2.2A):</b></p>
 * <ul>
 *   <li>Returns explicit {@link AppointmentSummaryDTO} objects so raw {@code meetingLink}
 *       URLs and internal Google Calendar identifiers are never leaked in responses.</li>
 *   <li>Enforces {@code ROLE_ADMIN} on clinic-wide endpoints and strict doctor ownership
 *       checks on doctor/patient-scoped routes.</li>
 *   <li>Rejects client-spoofed {@code paymentStatus = SUCCESS} via {@link AppointmentService}.</li>
 * </ul>
 */
@RestController
@RequestMapping("/api/appointments")
@RequiredArgsConstructor
public class AppointmentController {

    private final AppointmentService appointmentService;
    private final MeetingAccessService meetingAccessService;

    /**
     * Strictly creates a brand-new appointment with a server-generated booking ID
     * ({@code POST /api/appointments}). Rejects any client-supplied {@code id},
     * {@code appointmentId}, {@code razorpayOrderId}, {@code paymentStatus=SUCCESS},
     * {@code meetingStatus}, {@code meetingLink}, or {@code meetingAccessToken}
     * (P23-CRIT-01), and rejects null/nonexistent/inactive doctors (P23-CRIT-02).
     *
     * <p>Mints a patient-scoped {@code meetingAccessToken} strictly for the newly created
     * booking returned in this single response — never for an existing appointment.</p>
     */
    @PostMapping
    public ResponseEntity<?> createAppointment(@Valid @RequestBody AppointmentCreateRequestDTO request) {
        try {
            if (request == null) {
                return ResponseEntity.badRequest().body("Appointment payload is required.");
            }
            appointmentService.rejectServerManagedCreateFields(
                    request.getId(),
                    request.getAppointmentId(),
                    request.getRazorpayOrderId(),
                    request.getPaymentId(),
                    request.getPaymentStatus(),
                    request.getStatus(),
                    request.getMeetingLink(),
                    request.getMeetingStatus(),
                    request.getMeetingProvider(),
                    request.getMeetingRequestId(),
                    request.getMeetingAccessToken(),
                    request.getGoogleEventId());

            Appointment candidate = Appointment.builder()
                    .fullName(request.getFullName())
                    .age(request.getAge())
                    .phone(request.getPhone())
                    .email(request.getEmail())
                    .issue(request.getIssue())
                    .investigations(request.getInvestigations())
                    .appointmentDate(request.getAppointmentDate())
                    .slot(request.getSlot())
                    .consent(request.getConsent())
                    .doctorId(request.getDoctorId())
                    .consultantType(request.getConsultantType())
                    .medicalReports("")
                    .build();

            Appointment savedAppointment = appointmentService.saveAppointment(candidate);
            String patientToken = meetingAccessService.generateToken(
                    savedAppointment.getAppointmentId(), "PATIENT");
            return ResponseEntity.ok(AppointmentSummaryDTO.fromEntity(savedAppointment, patientToken));
        } catch (IllegalArgumentException ex) {
            return ResponseEntity.badRequest().body(ex.getMessage());
        } catch (IllegalStateException | DataIntegrityViolationException ex) {
            return ResponseEntity.status(HttpStatus.CONFLICT)
                    .body("Selected time slot is already booked.");
        }
    }

    /**
     * Retired legacy endpoint (Phase 2.7 / P23-HIGH-01). Direct client-supplied filename
     * attachment is disabled to prevent cross-patient report-reference injection. Use
     * {@code POST /api/appointments/{id}/reports} instead.
     */
    @PutMapping("/{id}/reports")
    public ResponseEntity<String> attachMedicalReportsRetired(@PathVariable Long id) {
        return ResponseEntity.status(HttpStatus.GONE)
                .body("Endpoint retired. Upload reports directly via POST /api/appointments/{id}/reports.");
    }

    @PreAuthorize("hasRole('ADMIN')")
    @GetMapping("/dashboard/stats")
    public ResponseEntity<AppointmentStatsDTO> getDashboardStats() {
        return ResponseEntity.ok(appointmentService.getDashboardStats());
    }

    @PreAuthorize("hasRole('ADMIN')")
    @GetMapping("/recent")
    public ResponseEntity<List<AppointmentSummaryDTO>> getRecentAppointments() {
        return ResponseEntity.ok(appointmentService.getRecentAppointments().stream()
                .map(AppointmentSummaryDTO::fromEntity)
                .toList());
    }

    @GetMapping("/doctor/{doctorId}/patient/{appointmentId}")
    public ResponseEntity<?> getPatientDetails(
            @PathVariable Long doctorId,
            @PathVariable Long appointmentId) {
        if (!meetingAccessService.canAccessDoctor(doctorId)) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN).body("Access denied.");
        }
        return ResponseEntity.ok(AppointmentSummaryDTO.fromEntity(
                appointmentService.getPatientDetails(doctorId, appointmentId)));
    }

    @GetMapping("/available-slots")
    public ResponseEntity<List<String>> getAvailableSlots(
            @RequestParam Long doctorId,
            @RequestParam LocalDate date) {
        return ResponseEntity.ok(appointmentService.getAvailableSlots(doctorId, date));
    }

    @PreAuthorize("hasRole('ADMIN')")
    @GetMapping("/all")
    public ResponseEntity<List<AppointmentSummaryDTO>> getAllAppointments() {
        return ResponseEntity.ok(appointmentService.getAllAppointments().stream()
                .map(AppointmentSummaryDTO::fromEntity)
                .toList());
    }

    @GetMapping("/{id}")
    public ResponseEntity<?> getAppointmentById(@PathVariable Long id) {
        Appointment appointment = appointmentService.getAppointmentById(id);
        if (!meetingAccessService.isAuthenticatedOwnerOrAdmin(appointment)) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN).body("Access denied.");
        }
        return ResponseEntity.ok(AppointmentSummaryDTO.fromEntity(appointment));
    }

    @GetMapping("/doctor/{doctorId}")
    public ResponseEntity<?> getDoctorAppointments(@PathVariable Long doctorId) {
        if (!meetingAccessService.canAccessDoctor(doctorId)) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN).body("Access denied.");
        }
        return ResponseEntity.ok(appointmentService.getDoctorAppointments(doctorId).stream()
                .map(AppointmentSummaryDTO::fromEntity)
                .toList());
    }

    @GetMapping("/doctor/{doctorId}/dashboard")
    public ResponseEntity<?> getDoctorDashboard(@PathVariable Long doctorId) {
        if (!meetingAccessService.canAccessDoctor(doctorId)) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN).body("Access denied.");
        }
        DoctorDashboardDTO dto = appointmentService.getDoctorDashboard(doctorId);
        return ResponseEntity.ok(dto);
    }

    @PreAuthorize("hasRole('ADMIN')")
    @PutMapping("/{id}/status")
    public ResponseEntity<?> updateStatus(
            @PathVariable Long id,
            @RequestParam String status) {
        try {
            Appointment updatedAppointment = appointmentService.updateAppointmentStatus(id, status);
            return ResponseEntity.ok(AppointmentSummaryDTO.fromEntity(updatedAppointment));
        } catch (IllegalArgumentException ex) {
            return ResponseEntity.badRequest().body(ex.getMessage());
        } catch (IllegalStateException | DataIntegrityViolationException ex) {
            return ResponseEntity.status(HttpStatus.CONFLICT).body(ex.getMessage());
        }
    }

    @PutMapping("/doctor/{doctorId}/consultation/{appointmentId}/start")
    public ResponseEntity<?> startConsultation(
            @PathVariable Long doctorId,
            @PathVariable Long appointmentId) {
        if (!meetingAccessService.canAccessDoctor(doctorId)) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN).body("Access denied.");
        }
        return ResponseEntity.ok(AppointmentSummaryDTO.fromEntity(
                appointmentService.startConsultation(doctorId, appointmentId)));
    }

    @PutMapping("/doctor/{doctorId}/consultation/{appointmentId}/complete")
    public ResponseEntity<?> completeConsultation(
            @PathVariable Long doctorId,
            @PathVariable Long appointmentId) {
        if (!meetingAccessService.canAccessDoctor(doctorId)) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN).body("Access denied.");
        }
        return ResponseEntity.ok(AppointmentSummaryDTO.fromEntity(
                appointmentService.completeConsultation(doctorId, appointmentId)));
    }

    @GetMapping("/doctor/{doctorId}/today")
    public ResponseEntity<?> getTodayAppointments(@PathVariable Long doctorId) {
        if (!meetingAccessService.canAccessDoctor(doctorId)) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN).body("Access denied.");
        }
        return ResponseEntity.ok(appointmentService.getTodayAppointments(doctorId).stream()
                .map(AppointmentSummaryDTO::fromEntity)
                .toList());
    }

    @GetMapping("/doctor/{doctorId}/upcoming")
    public ResponseEntity<?> getUpcomingAppointments(@PathVariable Long doctorId) {
        if (!meetingAccessService.canAccessDoctor(doctorId)) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN).body("Access denied.");
        }
        return ResponseEntity.ok(appointmentService.getUpcomingAppointments(doctorId).stream()
                .map(AppointmentSummaryDTO::fromEntity)
                .toList());
    }

    /**
     * Retired legacy upload endpoint (Phase 2.7 / P23-HIGH-01). Ephemeral local disk
     * uploads are disabled; use {@code POST /api/appointments/{id}/reports} instead.
     */
    @PostMapping("/upload-medical-reports")
    public ResponseEntity<String> uploadMedicalReportsRetired() {
        return ResponseEntity.status(HttpStatus.GONE)
                .body("Endpoint retired. Upload reports via POST /api/appointments/{id}/reports.");
    }

    @PreAuthorize("hasRole('ADMIN')")
    @DeleteMapping("/{id}")
    public ResponseEntity<?> deleteAppointment(@PathVariable Long id) {
        try {
            appointmentService.deleteAppointment(id);
            return ResponseEntity.noContent().build();
        } catch (DataIntegrityViolationException ex) {
            // Protect medical records referenced via ON DELETE RESTRICT FK without exposing SQL internals (P27R-LOW-04).
            return ResponseEntity.status(HttpStatus.CONFLICT)
                    .body("Cannot delete appointment with associated medical reports. Use the clinic-approved retention process.");
        }
    }
}
