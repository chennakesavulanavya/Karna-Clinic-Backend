package com.karnaclinic.service.impl;

import com.karnaclinic.entity.Doctor;
import com.karnaclinic.repository.DoctorRepository;
import com.karnaclinic.service.DoctorService;

import lombok.RequiredArgsConstructor;

import org.springframework.stereotype.Service;

import java.util.List;

@Service
@RequiredArgsConstructor
public class DoctorServiceImpl implements DoctorService {

    private final DoctorRepository doctorRepository;

    @Override
    public Doctor createDoctor(Doctor doctor) {
        return doctorRepository.save(doctor);
    }

    @Override
    public Doctor updateDoctor(Long id, Doctor doctor) {

        Doctor existing = doctorRepository.findById(id)
                .orElseThrow(() -> new RuntimeException("Doctor not found"));

        existing.setFullName(doctor.getFullName());
        existing.setSpecialization(doctor.getSpecialization());
        existing.setQualification(doctor.getQualification());
        existing.setExperience(doctor.getExperience());
        existing.setBio(doctor.getBio());
        existing.setImageUrl(doctor.getImageUrl());
        existing.setConsultationFee(doctor.getConsultationFee());
        existing.setAvailable(doctor.getAvailable());

        return doctorRepository.save(existing);
    }

    @Override
    public void deleteDoctor(Long id) {
        doctorRepository.deleteById(id);
    }

    @Override
    public Doctor getDoctor(Long id) {
        return doctorRepository.findById(id)
                .orElseThrow(() -> new RuntimeException("Doctor not found"));
    }

    @Override
    public List<Doctor> getAllDoctors() {
        return doctorRepository.findAllByOrderByDisplayOrderAsc();
    }

    @Override
    public List<Doctor> getAvailableDoctors() {
        return doctorRepository.findByAvailableTrueOrderByDisplayOrderAsc();
    }

    @Override
    public Doctor toggleAvailability(Long id) {

        Doctor doctor = getDoctor(id);

        doctor.setAvailable(!doctor.getAvailable());

        return doctorRepository.save(doctor);
    }
}