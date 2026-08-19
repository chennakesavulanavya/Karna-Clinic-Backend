package com.karnaclinic.service;

import com.karnaclinic.dto.DoctorLoginRequestDTO;
import com.karnaclinic.dto.DoctorLoginResponseDTO;

public interface DoctorAuthService {

    DoctorLoginResponseDTO login(DoctorLoginRequestDTO request);

}