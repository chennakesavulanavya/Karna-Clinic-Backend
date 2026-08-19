package com.karnaclinic.dto;

import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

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
}