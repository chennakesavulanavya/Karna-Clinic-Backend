package com.karnaclinic.controller;

import com.karnaclinic.entity.Doctor;
import com.karnaclinic.service.DoctorService;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.UUID;

import org.springframework.web.multipart.MultipartFile;

import com.karnaclinic.dto.ImageUploadResponseDTO;
import com.karnaclinic.repository.DoctorRepository;


import java.util.List;

@RestController
@RequestMapping("/api/doctors")
@RequiredArgsConstructor
@CrossOrigin(origins = "*")
public class DoctorController {

    private final DoctorService doctorService;
    private final DoctorRepository doctorRepository;


    // PUBLIC API
    @GetMapping("/public")
    public ResponseEntity<List<Doctor>> getAvailableDoctors() {
        return ResponseEntity.ok(doctorRepository.findByAvailableTrueOrderByDisplayOrderAsc());
    }

    @GetMapping("/{id}")
    public ResponseEntity<Doctor> getDoctor(@PathVariable Long id) {
        return ResponseEntity.ok(doctorService.getDoctor(id));
    }

    // ADMIN APIS

    @GetMapping("/admin/all")
    public ResponseEntity<List<Doctor>> getAllDoctors() {
        return ResponseEntity.ok(doctorService.getAllDoctors());
    }

    @PostMapping("/admin")
    public ResponseEntity<Doctor> createDoctor(@RequestBody Doctor doctor) {
        return ResponseEntity.ok(doctorService.createDoctor(doctor));
    }

    @PutMapping("/admin/{id}")
    public ResponseEntity<Doctor> updateDoctor(
            @PathVariable Long id,
            @RequestBody Doctor doctor) {

        return ResponseEntity.ok(
                doctorService.updateDoctor(id, doctor)
        );
    }

    @DeleteMapping("/admin/{id}")
    public ResponseEntity<Void> deleteDoctor(@PathVariable Long id) {

        doctorService.deleteDoctor(id);

        return ResponseEntity.noContent().build();
    }

    @PutMapping("/admin/{id}/toggle")
    public ResponseEntity<Doctor> toggleDoctor(
            @PathVariable Long id) {

        return ResponseEntity.ok(
                doctorService.toggleAvailability(id)
        );
    }
    
    
    @PostMapping("/admin/upload")
    public ImageUploadResponseDTO uploadDoctorImage(
            @RequestParam("file") MultipartFile file)
            throws IOException {

        String uploadDir =
                "uploads/doctors/";

        File directory = new File(uploadDir);

        if (!directory.exists()) {
            directory.mkdirs();
        }

        String extension =
                file.getOriginalFilename()
                    .substring(file.getOriginalFilename().lastIndexOf("."));

        String fileName =
                UUID.randomUUID() + extension;

        Path filePath =
                Paths.get(uploadDir + fileName);

        Files.write(filePath, file.getBytes());

        String imageUrl =
                "/uploads/doctors/" + fileName;

        return new ImageUploadResponseDTO(imageUrl);
    }
}