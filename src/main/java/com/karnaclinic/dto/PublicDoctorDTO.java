package com.karnaclinic.dto;

import com.karnaclinic.entity.Doctor;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * Explicit public catalog DTO returned by unauthenticated doctor discovery endpoints.
 *
 * <p><b>Why this DTO exists (P23-CRIT-03):</b> Serves strictly the fields needed for
 * public doctor cards and slot booking while excluding {@code passwordHash}, {@code email},
 * {@code phone}, {@code active}, {@code lastLogin}, {@code role}, and {@code createdAt}.
 * Never relies on {@code @JsonIgnore} alone as the API boundary.</p>
 */
@Data
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class PublicDoctorDTO {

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
    private Boolean isAdmin;

    public static PublicDoctorDTO fromEntity(Doctor doctor) {
        if (doctor == null) {
            return null;
        }
        return PublicDoctorDTO.builder()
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
                .isAdmin(doctor.getIsAdmin())
                .build();
    }
}
