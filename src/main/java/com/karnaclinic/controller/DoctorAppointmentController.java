package com.karnaclinic.controller;

import java.util.HashMap;
import java.util.Map;

import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import com.karnaclinic.dto.AppointmentSummaryDTO;
import com.karnaclinic.service.AppointmentService;
import com.karnaclinic.service.MeetingAccessService;

import lombok.RequiredArgsConstructor;

/**
 * REST controller powering Doctor Portal scheduling and consultation workflows under {@code /api/doctor}.
 *
 * <p><b>Security updates (Phase 2.2A):</b></p>
 * <ul>
 *   <li>Verifies authenticated caller owns {@code doctorId} (or holds {@code ROLE_ADMIN}),
 *       returning HTTP {@code 403} for cross-doctor access attempts.</li>
 *   <li>Returns explicit {@link AppointmentSummaryDTO} payloads without raw {@code meetingLink}
 *       or internal Google Calendar identifiers.</li>
 * </ul>
 */
@RestController
@RequestMapping("/api/doctor")
@RequiredArgsConstructor
public class DoctorAppointmentController {

    private final AppointmentService appointmentService;
    private final MeetingAccessService meetingAccessService;

    @GetMapping("/dashboard/{doctorId}")
    public ResponseEntity<?> getDashboard(@PathVariable Long doctorId) {
        if (!meetingAccessService.canAccessDoctor(doctorId)) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN).body("Access denied.");
        }
        Map<String, Object> response = new HashMap<>();
        response.put("todayAppointments", appointmentService.getDoctorTodayAppointments(doctorId));
        response.put("completedAppointments", appointmentService.getDoctorCompletedAppointments(doctorId));
        response.put("totalAppointments", appointmentService.getDoctorTotalAppointments(doctorId));
        response.put("upcomingAppointments", appointmentService.getUpcomingAppointments(doctorId).size());
        return ResponseEntity.ok(response);
    }

    @GetMapping("/appointments/today/{doctorId}")
    public ResponseEntity<?> getTodayAppointments(@PathVariable Long doctorId) {
        if (!meetingAccessService.canAccessDoctor(doctorId)) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN).body("Access denied.");
        }
        return ResponseEntity.ok(appointmentService.getTodayAppointments(doctorId).stream()
                .map(AppointmentSummaryDTO::fromEntity)
                .toList());
    }

    @GetMapping("/appointments/upcoming/{doctorId}")
    public ResponseEntity<?> getUpcomingAppointments(@PathVariable Long doctorId) {
        if (!meetingAccessService.canAccessDoctor(doctorId)) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN).body("Access denied.");
        }
        return ResponseEntity.ok(appointmentService.getUpcomingAppointments(doctorId).stream()
                .map(AppointmentSummaryDTO::fromEntity)
                .toList());
    }

    @GetMapping("/appointments/{doctorId}")
    public ResponseEntity<?> getDoctorAppointments(@PathVariable Long doctorId) {
        if (!meetingAccessService.canAccessDoctor(doctorId)) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN).body("Access denied.");
        }
        return ResponseEntity.ok(appointmentService.getDoctorAppointments(doctorId).stream()
                .map(AppointmentSummaryDTO::fromEntity)
                .toList());
    }

    @GetMapping("/patient/{doctorId}/{appointmentId}")
    public ResponseEntity<?> getPatientDetails(
            @PathVariable Long doctorId,
            @PathVariable Long appointmentId) {
        if (!meetingAccessService.canAccessDoctor(doctorId)) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN).body("Access denied.");
        }
        return ResponseEntity.ok(AppointmentSummaryDTO.fromEntity(
                appointmentService.getPatientDetails(doctorId, appointmentId)));
    }

    @PutMapping("/consultation/start/{doctorId}/{appointmentId}")
    public ResponseEntity<?> startConsultation(
            @PathVariable Long doctorId,
            @PathVariable Long appointmentId) {
        if (!meetingAccessService.canAccessDoctor(doctorId)) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN).body("Access denied.");
        }
        return ResponseEntity.ok(AppointmentSummaryDTO.fromEntity(
                appointmentService.startConsultation(doctorId, appointmentId)));
    }

    @PutMapping("/consultation/complete/{doctorId}/{appointmentId}")
    public ResponseEntity<?> completeConsultation(
            @PathVariable Long doctorId,
            @PathVariable Long appointmentId) {
        if (!meetingAccessService.canAccessDoctor(doctorId)) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN).body("Access denied.");
        }
        return ResponseEntity.ok(AppointmentSummaryDTO.fromEntity(
                appointmentService.completeConsultation(doctorId, appointmentId)));
    }
}
