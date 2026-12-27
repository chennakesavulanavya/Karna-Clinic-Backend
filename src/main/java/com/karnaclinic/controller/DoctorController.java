package com.karnaclinic.controller;

import java.util.List;
import java.util.Map;

import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

import com.karnaclinic.dto.AdminDoctorDTO;
import com.karnaclinic.dto.DoctorRequestDTO;
import com.karnaclinic.dto.ImageUploadResponseDTO;
import com.karnaclinic.dto.PublicDoctorDTO;
import com.karnaclinic.entity.Doctor;
import com.karnaclinic.exception.ResourceNotFoundException;
import com.karnaclinic.repository.DoctorRepository;
import com.karnaclinic.service.DoctorService;
import com.karnaclinic.service.FileValidationService;
import com.karnaclinic.service.FileValidationService.ValidatedFile;
import com.karnaclinic.service.SupabaseStorageService;

import lombok.RequiredArgsConstructor;

/**
 * REST controller managing public doctor listings and admin doctor CRUD operations
 * under {@code /api/doctors}.
 *
 * <p><b>Security hardening (P23-CRIT-03):</b> Every endpoint returns an explicit DTO
 * ({@link PublicDoctorDTO} for public discovery, {@link AdminDoctorDTO} for admin CRUD).
 * Raw {@code Doctor} entities and {@code passwordHash} are never serialized.</p>
 */
@RestController
@RequestMapping("/api/doctors")
@RequiredArgsConstructor
public class DoctorController {

    private final DoctorService doctorService;
    private final DoctorRepository doctorRepository;
    private final FileValidationService fileValidationService;
    private final SupabaseStorageService supabaseStorageService;

    // PUBLIC APIS — return minimal PublicDoctorDTO only (no email, phone, passwordHash, login state).
    @GetMapping("/public")
    public ResponseEntity<List<PublicDoctorDTO>> getAvailableDoctors() {
        return ResponseEntity.ok(doctorService.getActiveAvailableDoctors().stream()
                .map(PublicDoctorDTO::fromEntity)
                .toList());
    }

    @GetMapping("/admin-doctor")
    public ResponseEntity<PublicDoctorDTO> getAdminDoctor() {
        return ResponseEntity.ok(PublicDoctorDTO.fromEntity(doctorService.getAdminDoctor()));
    }

    @GetMapping("/{id}")
    public ResponseEntity<?> getDoctor(@PathVariable Long id) {
        Doctor doctor;
        try {
            doctor = doctorService.getDoctor(id);
        } catch (ResourceNotFoundException ex) {
            return ResponseEntity.status(HttpStatus.NOT_FOUND)
                    .body(Map.of("error", "NOT_FOUND", "message", "Doctor not found."));
        }
        if (!Boolean.TRUE.equals(doctor.getActive())) {
            return ResponseEntity.status(HttpStatus.NOT_FOUND)
                    .body(Map.of("error", "NOT_FOUND", "message", "Doctor not found."));
        }
        return ResponseEntity.ok(PublicDoctorDTO.fromEntity(doctor));
    }

    // ADMIN APIS — restricted to ROLE_ADMIN and return AdminDoctorDTO (excludes passwordHash).
    @PreAuthorize("hasRole('ADMIN')")
    @GetMapping("/admin/all")
    public ResponseEntity<List<AdminDoctorDTO>> getAllDoctors() {
        return ResponseEntity.ok(doctorService.getAllDoctors().stream()
                .map(AdminDoctorDTO::fromEntity)
                .toList());
    }

    @PreAuthorize("hasRole('ADMIN')")
    @PostMapping("/admin")
    public ResponseEntity<AdminDoctorDTO> createDoctor(@RequestBody DoctorRequestDTO request) {
        return ResponseEntity.ok(AdminDoctorDTO.fromEntity(doctorService.createDoctor(request)));
    }

    @PreAuthorize("hasRole('ADMIN')")
    @PutMapping("/admin/{id}")
    public ResponseEntity<?> updateDoctor(
            @PathVariable Long id,
            @RequestBody DoctorRequestDTO request) {
        try {
            return ResponseEntity.ok(AdminDoctorDTO.fromEntity(doctorService.updateDoctor(id, request)));
        } catch (IllegalStateException ex) {
            return ResponseEntity.status(HttpStatus.CONFLICT).body(Map.of(
                    "error", "DOCTOR_INACTIVE",
                    "message", ex.getMessage()));
        }
    }

    @PreAuthorize("hasRole('ADMIN')")
    @DeleteMapping("/admin/{id}")
    public ResponseEntity<?> deleteDoctor(@PathVariable Long id, Authentication authentication) {
        String actorSubject = authentication != null ? authentication.getName() : null;
        try {
            doctorService.deleteDoctor(id, actorSubject);
            return ResponseEntity.noContent().build();
        } catch (IllegalStateException ex) {
            return ResponseEntity.status(HttpStatus.CONFLICT).body(Map.of(
                    "error", "DOCTOR_DELETION_NOT_ALLOWED",
                    "message", ex.getMessage()));
        } catch (DataIntegrityViolationException ex) {
            return ResponseEntity.status(HttpStatus.CONFLICT).body(Map.of(
                    "error", "DOCTOR_HAS_RECORDS",
                    "message", "Cannot delete doctor because existing appointments, prescriptions, or audit records reference this doctor. Deactivate the doctor instead."));
        }
    }

    @PreAuthorize("hasRole('ADMIN')")
    @PutMapping("/admin/{id}/toggle")
    public ResponseEntity<?> toggleDoctor(@PathVariable Long id) {
        try {
            return ResponseEntity.ok(AdminDoctorDTO.fromEntity(doctorService.toggleAvailability(id)));
        } catch (IllegalStateException ex) {
            return ResponseEntity.status(HttpStatus.CONFLICT).body(Map.of(
                    "error", "DOCTOR_INACTIVE",
                    "message", ex.getMessage()));
        }
    }

    @PreAuthorize("hasRole('ADMIN')")
    @PutMapping("/admin/{id}/active")
    public ResponseEntity<?> setDoctorActive(
            @PathVariable Long id,
            @RequestBody com.karnaclinic.dto.DoctorActiveRequestDTO request,
            Authentication authentication) {
        if (request == null || request.getActive() == null) {
            return ResponseEntity.badRequest().body(Map.of(
                    "error", "INVALID_REQUEST",
                    "message", "The 'active' boolean field is required."));
        }
        String actorSubject = authentication != null ? authentication.getName() : null;
        try {
            return ResponseEntity.ok(AdminDoctorDTO.fromEntity(
                    doctorService.setDoctorActive(id, request.getActive(), actorSubject)));
        } catch (IllegalStateException ex) {
            return ResponseEntity.status(HttpStatus.CONFLICT).body(Map.of(
                    "error", "DEACTIVATION_NOT_ALLOWED",
                    "message", ex.getMessage()));
        }
    }

    /**
     * Admin-only doctor profile image upload backed by Supabase Storage ({@code doctor-images}
     * bucket) with UUID object keys and extension/MIME/magic-byte validation (Phase 2.7 /
     * P23-MED-06). Removes browser-side anonymous write dependency and ephemeral local disk.
     */
    @PreAuthorize("hasRole('ADMIN')")
    @PostMapping("/admin/upload")
    public ResponseEntity<?> uploadDoctorImage(@RequestParam("file") MultipartFile file) {
        try {
            if (!supabaseStorageService.isConfigured()) {
                return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
                        .body("Doctor image storage is not configured.");
            }
            ValidatedFile validated = fileValidationService.validateDoctorImage(file);
            String objectKey = fileValidationService.buildDoctorImageObjectKey(validated.extension());
            String publicUrl = supabaseStorageService.uploadPublicImage(
                    supabaseStorageService.getDoctorImagesBucket(),
                    objectKey,
                    validated.bytes(),
                    validated.canonicalContentType());
            return ResponseEntity.ok(new ImageUploadResponseDTO(publicUrl));
        } catch (IllegalArgumentException ex) {
            return ResponseEntity.badRequest().body(ex.getMessage());
        } catch (IllegalStateException ex) {
            return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).body(ex.getMessage());
        }
    }
}
