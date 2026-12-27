package com.karnaclinic.repository;

import java.util.List;

import org.springframework.data.jpa.repository.JpaRepository;

import com.karnaclinic.entity.AppointmentReassignment;

/** Repository persisting durable appointment reassignment audit records ({@code V10}). */
public interface AppointmentReassignmentRepository extends JpaRepository<AppointmentReassignment, Long> {

    List<AppointmentReassignment> findByAppointmentIdOrderByCreatedAtDesc(Long appointmentId);

    List<AppointmentReassignment> findByPreviousDoctorIdOrderByCreatedAtDesc(Long previousDoctorId);
}
