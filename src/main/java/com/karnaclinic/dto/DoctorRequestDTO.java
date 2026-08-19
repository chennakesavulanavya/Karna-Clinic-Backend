package com.karnaclinic.dto;

import lombok.Data;

@Data
public class DoctorRequestDTO {

    private String fullName;

    private String specialization;

    private String qualification;

    private String experience;

    private String bio;

    private String imageUrl;

    private Double consultationFee;

    private Boolean available;

    private Integer displayOrder;

    // Login Details
    private String email;

    private String phone;

    private String password;
}