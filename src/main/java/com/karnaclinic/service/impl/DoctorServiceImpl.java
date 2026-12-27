package com.karnaclinic.service.impl;

import java.util.List;
import java.util.Optional;

import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;

import com.karnaclinic.dto.DoctorRequestDTO;
import com.karnaclinic.entity.Doctor;
import com.karnaclinic.entity.DoctorRole;
import com.karnaclinic.exception.ResourceNotFoundException;
import com.karnaclinic.repository.DoctorRepository;
import com.karnaclinic.service.DoctorService;

import lombok.RequiredArgsConstructor;

/**
 * Concrete {@link DoctorService} implementation managing doctor CRUD operations,
 * availability toggles, and BCrypt password hashing on creation/update.
 *
 * <p>Architectural role: Service layer injected into {@code DoctorController} via Lombok
 * constructor injection. Always assigns {@link DoctorRole#DOCTOR} to newly created doctors
 * and only re-hashes passwords on update when a non-blank password is provided so admin
 * profile edits do not accidentally wipe existing credentials.</p>
 */
@Service
@RequiredArgsConstructor
public class DoctorServiceImpl implements DoctorService {

	private final DoctorRepository doctorRepository;

	private final PasswordEncoder passwordEncoder;

    /**
     * Creates a new doctor record, forcing {@link DoctorRole#DOCTOR} and BCrypt-hashing
     * the incoming plaintext password before persistence.
     */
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

    /**
     * Updates profile fields for an existing doctor. Re-hashes the password only when a
     * non-blank replacement is supplied so normal profile edits keep existing credentials.
     */
	@Override
	public Doctor updateDoctor(Long id, DoctorRequestDTO request) {

		Doctor doctor = getDoctor(id);

		// Enforce inactive-doctor availability invariant (P3513-HIGH-02).
		if (!Boolean.TRUE.equals(doctor.getActive()) && Boolean.TRUE.equals(request.getAvailable())) {
			throw new IllegalStateException(
					"Cannot set availability to true for an inactive doctor account. Reactivate the doctor first.");
		}

		doctor.setFullName(request.getFullName());
		doctor.setSpecialization(request.getSpecialization());
		doctor.setQualification(request.getQualification());
		doctor.setExperience(request.getExperience());
		doctor.setBio(request.getBio());
		doctor.setImageUrl(request.getImageUrl());
		doctor.setConsultationFee(request.getConsultationFee());
		doctor.setAvailable(Boolean.TRUE.equals(doctor.getActive()) ? request.getAvailable() : Boolean.FALSE);
		doctor.setDisplayOrder(request.getDisplayOrder());

		doctor.setEmail(request.getEmail());
		doctor.setPhone(request.getPhone());

		if (request.getPassword() != null && !request.getPassword().trim().isEmpty()) {

			doctor.setPasswordHash(passwordEncoder.encode(request.getPassword()));
		}

		return doctorRepository.save(doctor);
	}

    /**
     * Deletes an unreferenced non-admin doctor account while blocking self-deletion and
     * designated-admin deletion (Phase 3.5.16 / P3515-MED-01). Missing IDs remain
     * idempotent no-ops ({@code 204 No Content}) to preserve the established API contract.
     */
	@Override
	public void deleteDoctor(Long id, String actorSubject) {
		Optional<Doctor> opt = doctorRepository.findById(id);
		if (opt.isEmpty()) {
			return;
		}
		Doctor doctor = opt.get();
		if (actorSubject != null && actorSubject.equals(String.valueOf(doctor.getId()))) {
			throw new IllegalStateException("You cannot delete your own account.");
		}
		if (Boolean.TRUE.equals(doctor.getIsAdmin())) {
			throw new IllegalStateException(
					"The designated admin doctor account cannot be deleted.");
		}
		doctorRepository.deleteById(id);
	}

	@Override
	public Doctor getDoctor(Long id) {

		return doctorRepository.findById(id)
				.orElseThrow(() -> new ResourceNotFoundException("Doctor not found."));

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
	public List<Doctor> getActiveAvailableDoctors() {

		return doctorRepository.findByActiveTrueAndAvailableTrueOrderByDisplayOrderAsc();

	}

    /**
     * Inverts the doctor's {@code available} flag and persists the updated entity.
     * Null-safe and prevents enabling bookings on an inactive doctor account (Phase 3.5.12).
     */
	@Override
	public Doctor toggleAvailability(Long id) {

		Doctor doctor = getDoctor(id);
		boolean currentlyAvailable = Boolean.TRUE.equals(doctor.getAvailable());
		boolean nextAvailable = !currentlyAvailable;
		if (nextAvailable && !Boolean.TRUE.equals(doctor.getActive())) {
			throw new IllegalStateException(
					"Cannot enable bookings for an inactive doctor account. Reactivate the doctor first.");
		}
		doctor.setAvailable(nextAvailable);

		return doctorRepository.save(doctor);
	}

    /**
     * Activates or deactivates a doctor account without deleting historical records (Phase 3.5.12).
     * <ul>
     *   <li>Deactivating ({@code active = false}) atomically sets {@code available = false} so the
     *       doctor immediately disappears from patient booking.</li>
     *   <li>Reactivating ({@code active = true}) restores {@code active = true} only and keeps
     *       {@code available} unchanged until an admin explicitly enables bookings.</li>
     * </ul>
     */
    /**
     * Activates or deactivates a doctor account with self-deactivation and designated-admin
     * protection (Phase 3.5.14 / P3513-HIGH-01).
     */
	@Override
	public Doctor setDoctorActive(Long id, boolean active, String actorSubject) {
		Doctor doctor = getDoctor(id);
		if (!active) {
			if (actorSubject != null && actorSubject.equals(String.valueOf(doctor.getId()))) {
				throw new IllegalStateException("You cannot deactivate your own account.");
			}
			if (Boolean.TRUE.equals(doctor.getIsAdmin())) {
				throw new IllegalStateException(
						"The designated admin doctor account cannot be deactivated.");
			}
		}
		doctor.setActive(active);
		if (!active) {
			doctor.setAvailable(false);
		}
		return doctorRepository.save(doctor);
	}

	@Override
	public Doctor getAdminDoctor() {

		return doctorRepository.findByIsAdminTrue()
				.orElseThrow(() -> new ResourceNotFoundException("Admin doctor not found."));

	}

}