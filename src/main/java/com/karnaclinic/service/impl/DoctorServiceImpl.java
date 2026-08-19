package com.karnaclinic.service.impl;

import java.util.List;

import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;

import com.karnaclinic.dto.DoctorRequestDTO;
import com.karnaclinic.entity.Doctor;
import com.karnaclinic.entity.DoctorRole;
import com.karnaclinic.repository.DoctorRepository;
import com.karnaclinic.service.DoctorService;

import lombok.RequiredArgsConstructor;

@Service
@RequiredArgsConstructor
public class DoctorServiceImpl implements DoctorService {

	private final DoctorRepository doctorRepository;

	private final PasswordEncoder passwordEncoder;

	@Override
	public Doctor createDoctor(DoctorRequestDTO request) {

		Doctor doctor = new Doctor();

		doctor.setFullName(request.getFullName());
		doctor.setSpecialization(request.getSpecialization());
		doctor.setQualification(request.getQualification());
		doctor.setExperience(request.getExperience());
		doctor.setBio(request.getBio());
		doctor.setImageUrl(request.getImageUrl());
		doctor.setConsultationFee(request.getConsultationFee());
		doctor.setAvailable(request.getAvailable());
		doctor.setDisplayOrder(request.getDisplayOrder());

		doctor.setEmail(request.getEmail());
		doctor.setPhone(request.getPhone());

		doctor.setRole(DoctorRole.DOCTOR);

		doctor.setPasswordHash(passwordEncoder.encode(request.getPassword()));

		return doctorRepository.save(doctor);
	}

	@Override
	public Doctor updateDoctor(Long id, DoctorRequestDTO request) {

		Doctor doctor = doctorRepository.findById(id).orElseThrow(() -> new RuntimeException("Doctor not found"));

		doctor.setFullName(request.getFullName());
		doctor.setSpecialization(request.getSpecialization());
		doctor.setQualification(request.getQualification());
		doctor.setExperience(request.getExperience());
		doctor.setBio(request.getBio());
		doctor.setImageUrl(request.getImageUrl());
		doctor.setConsultationFee(request.getConsultationFee());
		doctor.setAvailable(request.getAvailable());
		doctor.setDisplayOrder(request.getDisplayOrder());

		doctor.setEmail(request.getEmail());
		doctor.setPhone(request.getPhone());

		if (request.getPassword() != null && !request.getPassword().trim().isEmpty()) {

			doctor.setPasswordHash(passwordEncoder.encode(request.getPassword()));
		}

		return doctorRepository.save(doctor);
	}

	@Override
	public void deleteDoctor(Long id) {

		doctorRepository.deleteById(id);

	}

	@Override
	public Doctor getDoctor(Long id) {

		return doctorRepository.findById(id).orElseThrow(() -> new RuntimeException("Doctor not found"));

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

	@Override
	public Doctor getAdminDoctor() {

		return doctorRepository.findByIsAdminTrue().orElseThrow(() -> new RuntimeException("Admin doctor not found"));

	}

}