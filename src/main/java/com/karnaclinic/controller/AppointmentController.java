package com.karnaclinic.controller;

import java.util.List;

import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import com.karnaclinic.dto.AppointmentStatsDTO;
import com.karnaclinic.entity.Appointment;
import com.karnaclinic.service.AppointmentService;
import com.karnaclinic.dto.DoctorDashboardDTO;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.time.LocalDate;

import org.springframework.web.multipart.MultipartFile;

import lombok.RequiredArgsConstructor;

@RestController
@RequestMapping("/api/appointments")
@RequiredArgsConstructor

public class AppointmentController {

	private final AppointmentService appointmentService;
	/**
	 * Create Appointment
	 */
	@PostMapping
	public ResponseEntity<Appointment> createAppointment(@RequestBody Appointment appointment) {

		Appointment savedAppointment = appointmentService.saveAppointment(appointment);

		return ResponseEntity.ok(savedAppointment);
	}

	/**
	 * Dashboard Statistics
	 */
	@GetMapping("/dashboard/stats")
	public ResponseEntity<AppointmentStatsDTO> getDashboardStats() {

		return ResponseEntity.ok(appointmentService.getDashboardStats());
	}

	/**
	 * Recent Appointments
	 */
	@GetMapping("/recent")
	public ResponseEntity<List<Appointment>> getRecentAppointments() {

		return ResponseEntity.ok(appointmentService.getRecentAppointments());
	}

	@GetMapping("/doctor/{doctorId}/patient/{appointmentId}")
	public ResponseEntity<Appointment> getPatientDetails(

			@PathVariable Long doctorId,

			@PathVariable Long appointmentId) {

		return ResponseEntity.ok(appointmentService.getPatientDetails(doctorId, appointmentId));
	}

	/**
	 * Get Available Slots
	 */
	@GetMapping("/available-slots")
	public ResponseEntity<List<String>> getAvailableSlots(

			@RequestParam Long doctorId,

			@RequestParam LocalDate date

	) {

		return ResponseEntity.ok(

				appointmentService.getAvailableSlots(

						doctorId,

						date

				)

		);

	}

	/**
	 * All Appointments
	 */
	@GetMapping("/all")
	public ResponseEntity<List<Appointment>> getAllAppointments() {

		return ResponseEntity.ok(appointmentService.getAllAppointments());
	}

	/**
	 * Get Appointment By ID
	 */
	@GetMapping("/{id}")
	public ResponseEntity<Appointment> getAppointmentById(@PathVariable Long id) {

		Appointment appointment = appointmentService.getAppointmentById(id);

		return ResponseEntity.ok(appointment);
	}

	@GetMapping("/doctor/{doctorId}")
	public ResponseEntity<List<Appointment>> getDoctorAppointments(@PathVariable Long doctorId) {

		return ResponseEntity.ok(appointmentService.getDoctorAppointments(doctorId));
	}

	@GetMapping("/doctor/{doctorId}/dashboard")
	public ResponseEntity<DoctorDashboardDTO> getDoctorDashboard(@PathVariable Long doctorId) {

		return ResponseEntity.ok(appointmentService.getDoctorDashboard(doctorId));
	}

	/**
	 * Update Appointment Status BOOKED COMPLETED CANCELLED
	 */
	@PutMapping("/{id}/status")
	public ResponseEntity<Appointment> updateStatus(@PathVariable Long id, @RequestParam String status) {

		Appointment updatedAppointment = appointmentService.updateAppointmentStatus(id, status);

		return ResponseEntity.ok(updatedAppointment);
	}

	@PutMapping("/doctor/{doctorId}/consultation/{appointmentId}/start")
	public ResponseEntity<Appointment> startConsultation(

			@PathVariable Long doctorId,

			@PathVariable Long appointmentId) {

		return ResponseEntity.ok(appointmentService.startConsultation(doctorId, appointmentId));
	}

	@PutMapping("/doctor/{doctorId}/consultation/{appointmentId}/complete")
	public ResponseEntity<Appointment> completeConsultation(

			@PathVariable Long doctorId,

			@PathVariable Long appointmentId) {

		return ResponseEntity.ok(appointmentService.completeConsultation(doctorId, appointmentId));
	}

	@GetMapping("/doctor/{doctorId}/today")
	public ResponseEntity<List<Appointment>> getTodayAppointments(@PathVariable Long doctorId) {

		return ResponseEntity.ok(appointmentService.getTodayAppointments(doctorId));
	}

	@GetMapping("/doctor/{doctorId}/upcoming")
	public ResponseEntity<List<Appointment>> getUpcomingAppointments(@PathVariable Long doctorId) {

		return ResponseEntity.ok(appointmentService.getUpcomingAppointments(doctorId));
	}

	/** Reports Upload */
	@PostMapping("/upload-medical-reports")
	public ResponseEntity<List<String>> uploadMedicalReports(@RequestParam("files") MultipartFile[] files) {
		List<String> uploadedFiles = new ArrayList<>();

		try {

			String uploadDir = "uploads/medical-reports/";

			Files.createDirectories(Paths.get(uploadDir));

			for (MultipartFile file : files) {

				String fileName = System.currentTimeMillis() + "_" + file.getOriginalFilename();

				Path path = Paths.get(uploadDir, fileName);

				Files.copy(file.getInputStream(), path, StandardCopyOption.REPLACE_EXISTING);

				uploadedFiles.add(fileName);
			}

			return ResponseEntity.ok(uploadedFiles);

		} catch (Exception e) {

			return ResponseEntity.badRequest().body(new ArrayList<>());
		}
	}

	/**
	 * Delete Appointment
	 */
	@DeleteMapping("/{id}")
	public ResponseEntity<Void> deleteAppointment(@PathVariable Long id) {

		appointmentService.deleteAppointment(id);

		return ResponseEntity.noContent().build();
	}
}