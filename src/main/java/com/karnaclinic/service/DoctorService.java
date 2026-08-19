package com.karnaclinic.service;

import com.karnaclinic.entity.Doctor;
import com.karnaclinic.dto.*;

import java.util.List;

public interface DoctorService {

    Doctor createDoctor(DoctorRequestDTO request);

    Doctor updateDoctor(Long id, DoctorRequestDTO request);

    void deleteDoctor(Long id);

    Doctor getDoctor(Long id);

    List<Doctor> getAllDoctors();

    List<Doctor> getAvailableDoctors();

    Doctor toggleAvailability(Long id);
    
    Doctor getAdminDoctor();
}