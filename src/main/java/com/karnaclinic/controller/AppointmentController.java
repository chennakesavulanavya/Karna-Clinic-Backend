package com.karnaclinic.controller;

import java.util.List;

import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import com.karnaclinic.dto.AppointmentStatsDTO;
import com.karnaclinic.entity.Appointment;
import com.karnaclinic.service.AppointmentService;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;

import org.springframework.web.multipart.MultipartFile;

import lombok.RequiredArgsConstructor;

@RestController
@RequestMapping("/api/appointments")
@RequiredArgsConstructor
@CrossOrigin(origins = {"http://localhost:5173",
        "https://your-vercel-app.vercel.app","*"})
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

	/**
	 * Update Appointment Status BOOKED COMPLETED CANCELLED
	 */
	@PutMapping("/{id}/status")
	public ResponseEntity<Appointment> updateStatus(@PathVariable Long id, @RequestParam String status) {

		Appointment updatedAppointment = appointmentService.updateAppointmentStatus(id, status);

		return ResponseEntity.ok(updatedAppointment);
	}

	/**
	 * Screenshoots Store
	 */

	@PostMapping("/upload-screenshot")
	public ResponseEntity<String> uploadScreenshot(@RequestParam("file") MultipartFile file) {

		try {

			if (file.isEmpty()) {
				return ResponseEntity.badRequest().body("Please select a file");
			}

			String contentType = file.getContentType();

			if (contentType == null || !(contentType.equals("image/jpeg") || contentType.equals("image/jpg")
					|| contentType.equals("image/png"))) {

				return ResponseEntity.badRequest().body("Only JPG, JPEG and PNG files are allowed");
			}

			String fileName = System.currentTimeMillis() + "_" + file.getOriginalFilename();

			Path uploadPath = Paths.get("uploads/payments");

			if (!Files.exists(uploadPath)) {
				Files.createDirectories(uploadPath);
			}

			Files.copy(file.getInputStream(), uploadPath.resolve(fileName), StandardCopyOption.REPLACE_EXISTING);

			return ResponseEntity.ok(fileName);

		} catch (Exception e) {

			return ResponseEntity.badRequest().body("Upload failed: " + e.getMessage());
		}
	}
	
	/**Reports Upload*/
	@PostMapping("/upload-medical-reports")
	public ResponseEntity<List<String>> uploadMedicalReports(
	        @RequestParam("files") MultipartFile[] files
	) {
	    List<String> uploadedFiles = new ArrayList<>();

	    try {

	        String uploadDir =
	                "uploads/medical-reports/";

	        Files.createDirectories(
	                Paths.get(uploadDir)
	        );

	        for (MultipartFile file : files) {

	            String fileName =
	                    System.currentTimeMillis()
	                    + "_"
	                    + file.getOriginalFilename();

	            Path path =
	                    Paths.get(
	                            uploadDir,
	                            fileName
	                    );

	            Files.copy(
	                    file.getInputStream(),
	                    path,
	                    StandardCopyOption.REPLACE_EXISTING
	            );

	            uploadedFiles.add(fileName);
	        }

	        return ResponseEntity.ok(
	                uploadedFiles
	        );

	    } catch (Exception e) {

	        return ResponseEntity.badRequest()
	                .body(new ArrayList<>());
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