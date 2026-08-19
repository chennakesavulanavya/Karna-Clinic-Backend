package com.karnaclinic.dto;

import lombok.Data;

@Data
public class DoctorLoginRequestDTO {

    private String email;

    private String password;
}