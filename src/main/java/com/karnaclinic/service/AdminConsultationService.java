package com.karnaclinic.service;

import java.time.LocalDate;
import java.time.ZoneId;
import java.util.List;

import org.springframework.stereotype.Service;

import com.karnaclinic.entity.Appointment;

import com.karnaclinic.repository.AppointmentRepository;

/**
 * Service backing {@code AdminConsultationController} for viewing today's booked
 * appointments, viewing patient details, completing consultations, and listing completed history.
 *
 * <p>Architectural role: Delegates directly to {@link AppointmentRepository}.
 * <b>Note on actual behavior:</b> Despite the class name, none of its methods filter by
 * {@code consultantType = "ADMIN"}; {@link #getTodayConsultations()} calls native SQL
 * {@code findTodayAppointments()} (all {@code BOOKED} rows for PostgreSQL {@code CURRENT_DATE}),
 * and {@link #getCompletedConsultations()} returns all {@code COMPLETED} rows across doctors.</p>
 */
@Service
public class AdminConsultationService {

	private static final ZoneId INDIA_ZONE = ZoneId.of("Asia/Kolkata");

	private final AppointmentRepository appointmentRepository;

	public AdminConsultationService(AppointmentRepository appointmentRepository) {

		this.appointmentRepository = appointmentRepository;

	}

	/*
	 * |-------------------------------------------------------------------------- |
	 * GET TODAY ADMIN CONSULTATIONS
	 * |--------------------------------------------------------------------------
	 */

    /**
     * Returns today's {@code BOOKED} appointments using {@code Asia/Kolkata} (consistent
     * with {@code AppointmentReminderService} and Indian clinic hours, avoiding UTC
     * midnight drift from PostgreSQL {@code CURRENT_DATE}).
     * Note: does not filter by {@code consultantType = "ADMIN"}.
     */
	public List<Appointment> getTodayConsultations() {

		return appointmentRepository.findByAppointmentDateAndStatus(
				LocalDate.now(INDIA_ZONE),
				"BOOKED");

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

    /** Marks the given appointment as {@code COMPLETED} across all consultant types. */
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