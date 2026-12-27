package com.karnaclinic.dto;

import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * Response payload returned after successful doctor or admin authentication.
 *
 * <p>Architectural role: Safely projects non-secret {@code Doctor} profile attributes,
 * assigned {@code role}, {@code isAdmin} designation flag, and the server-issued custom
 * HMAC-SHA256 Bearer {@code token} without exposing {@code passwordHash}, {@code active},
 * or {@code lastLogin}.</p>
 */
@Data
@NoArgsConstructor
@AllArgsConstructor
public class DoctorLoginResponseDTO {

    private Long doctorId;

    private String fullName;

    private String email;

    private String phone;

    private String specialization;

    private String qualification;

    private String experience;

    private String bio;

    private String imageUrl;

    private Double consultationFee;

    private String role;

    private String token;

    private Boolean isAdmin;

    /** Backwards-compatible constructor excluding {@code isAdmin}. */
    public DoctorLoginResponseDTO(
            Long doctorId,
            String fullName,
            String email,
            String phone,
            String specialization,
            String qualification,
            String experience,
            String bio,
            String imageUrl,
            Double consultationFee,
            String role,
            String token) {
        this(doctorId, fullName, email, phone, specialization, qualification,
                experience, bio, imageUrl, consultationFee, role, token, null);
    }

    /** Backwards-compatible constructor excluding auth token and {@code isAdmin}. */
    public DoctorLoginResponseDTO(
            Long doctorId,
            String fullName,
            String email,
            String phone,
            String specialization,
            String qualification,
            String experience,
            String bio,
            String imageUrl,
            Double consultationFee,
            String role) {
        this(doctorId, fullName, email, phone, specialization, qualification,
                experience, bio, imageUrl, consultationFee, role, null, null);
    }
}