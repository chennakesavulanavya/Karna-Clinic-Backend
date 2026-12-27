package com.karnaclinic.dto;

import java.time.LocalDateTime;

import com.karnaclinic.entity.Doctor;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * Explicit administrative doctor management DTO returned exclusively by {@code ROLE_ADMIN}
 * endpoints ({@code /api/doctors/admin/**}).
 *
 * <p><b>Security rule (P23-CRIT-03):</b> Includes operational admin fields ({@code email},
 * {@code phone}, {@code active}, {@code lastLogin}, {@code role}) required by
 * {@code ManageDoctors.jsx}, while strictly excluding {@code passwordHash}.</p>
 */
@Data
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class AdminDoctorDTO {

    private Long id;
    private String fullName;
    private String specialization;
    private String qualification;
    private String experience;
    private String bio;
    private String imageUrl;
    private Double consultationFee;
    private Boolean available;
    private Integer displayOrder;
    private LocalDateTime createdAt;
    private String email;
    private String phone;
    private Boolean active;
    private LocalDateTime lastLogin;
    private String role;
    private Boolean isAdmin;

    public static AdminDoctorDTO fromEntity(Doctor doctor) {
        if (doctor == null) {
            return null;
        }
        return AdminDoctorDTO.builder()
                .id(doctor.getId())
                .fullName(doctor.getFullName())
                .specialization(doctor.getSpecialization())
                .qualification(doctor.getQualification())
                .experience(doctor.getExperience())
                .bio(doctor.getBio())
                .imageUrl(doctor.getImageUrl())
                .consultationFee(doctor.getConsultationFee())
                .available(doctor.getAvailable())
                .displayOrder(doctor.getDisplayOrder())
                .createdAt(doctor.getCreatedAt())
                .email(doctor.getEmail())
                .phone(doctor.getPhone())
                .active(doctor.getActive())
                .lastLogin(doctor.getLastLogin())
                .role(doctor.getRole() != null ? doctor.getRole().name() : null)
                .isAdmin(doctor.getIsAdmin())
                .build();
    }
}
