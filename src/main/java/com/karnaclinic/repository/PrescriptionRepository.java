package com.karnaclinic.repository;

import java.util.List;
import java.util.Optional;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;

import com.karnaclinic.entity.Prescription;

@Repository
public interface PrescriptionRepository extends JpaRepository<Prescription, Long> {

	/*
	 * Get latest prescription for appointment Prevents NonUniqueResultException
	 */
	Optional<Prescription> findFirstByAppointmentIdOrderByIdDesc(String appointmentId);

	/*
	 * Doctor prescription history
	 */
	List<Prescription> findByDoctorIdOrderByIdDesc(Long doctorId);

}