package com.karnaclinic.service.impl;

import java.time.LocalDateTime;

import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;

import com.karnaclinic.dto.DoctorLoginRequestDTO;
import com.karnaclinic.dto.DoctorLoginResponseDTO;
import com.karnaclinic.entity.Doctor;
import com.karnaclinic.repository.DoctorRepository;
import com.karnaclinic.service.DoctorAuthService;

@Service
public class DoctorAuthServiceImpl
        implements DoctorAuthService {

    private final DoctorRepository doctorRepository;

    private final PasswordEncoder passwordEncoder;

    public DoctorAuthServiceImpl(
            DoctorRepository doctorRepository,
            PasswordEncoder passwordEncoder) {

        this.doctorRepository = doctorRepository;
        this.passwordEncoder = passwordEncoder;
    }

    @Override
    public DoctorLoginResponseDTO login(
            DoctorLoginRequestDTO request) {

        Doctor doctor = doctorRepository
                .findByEmail(request.getEmail())
                .orElseThrow(() ->
                        new RuntimeException(
                                "Invalid email or password"));

        if (!Boolean.TRUE.equals(doctor.getActive())) {

            throw new RuntimeException(
                    "Doctor account is inactive.");
        }

        if (!passwordEncoder.matches(
                request.getPassword(),
                doctor.getPasswordHash())) {

            throw new RuntimeException(
                    "Invalid email or password");
        }

        doctor.setLastLogin(LocalDateTime.now());

        doctorRepository.save(doctor);

        return new DoctorLoginResponseDTO(

                doctor.getId(),

                doctor.getFullName(),

                doctor.getEmail(),

                doctor.getPhone(),

                doctor.getSpecialization(),

                doctor.getQualification(),

                doctor.getExperience(),

                doctor.getBio(),

                doctor.getImageUrl(),

                doctor.getConsultationFee(),

                doctor.getRole().name());
    }

}