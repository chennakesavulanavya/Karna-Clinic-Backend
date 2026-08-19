package com.karnaclinic.service;

import java.util.List;

import org.springframework.stereotype.Service;

import com.karnaclinic.entity.Appointment;

import com.karnaclinic.repository.AppointmentRepository;

@Service
public class AdminConsultationService {

	private final AppointmentRepository appointmentRepository;

	public AdminConsultationService(AppointmentRepository appointmentRepository) {

		this.appointmentRepository = appointmentRepository;

	}

	/*
	 * |-------------------------------------------------------------------------- |
	 * GET TODAY ADMIN CONSULTATIONS
	 * |--------------------------------------------------------------------------
	 */

	public List<Appointment> getTodayConsultations() {

		return appointmentRepository.findTodayAppointments();

	}

	/*
	 * |-------------------------------------------------------------------------- |
	 * GET SINGLE PATIENT DETAILS
	 * |--------------------------------------------------------------------------
	 */

	public Appointment getPatientDetails(Long appointmentId) {

		return appointmentRepository.findById(appointmentId)

				.orElseThrow(() -> new RuntimeException("Appointment not found"));

	}

	/*
	 * |-------------------------------------------------------------------------- |
	 * COMPLETE ADMIN CONSULTATION
	 * |--------------------------------------------------------------------------
	 */

	public Appointment completeConsultation(Long appointmentId) {

		Appointment appointment = getPatientDetails(appointmentId);

		appointment.setStatus("COMPLETED");

		return appointmentRepository.save(appointment);

	}

	/*
	 * |-------------------------------------------------------------------------- |
	 * COMPLETED CONSULTATION HISTORY
	 * |--------------------------------------------------------------------------
	 */

	public List<Appointment> getCompletedConsultations() {

		return appointmentRepository.findByStatus("COMPLETED");

	}

}