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
    public Doctor updateDoctor(Long id, Doctor updatedDoctor) {

        Doctor doctor = doctorRepository.findById(id)
                .orElseThrow(() -> new RuntimeException("Doctor not found"));

        doctor.setFullName(updatedDoctor.getFullName());
        doctor.setSpecialization(updatedDoctor.getSpecialization());
        doctor.setQualification(updatedDoctor.getQualification());
        doctor.setExperience(updatedDoctor.getExperience());
        doctor.setBio(updatedDoctor.getBio());
        doctor.setImageUrl(updatedDoctor.getImageUrl());
        doctor.setConsultationFee(updatedDoctor.getConsultationFee());
        doctor.setAvailable(updatedDoctor.getAvailable());

        return doctorRepository.save(doctor);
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