package com.karnaclinic.controller;

import java.util.List;

import org.springframework.web.bind.annotation.*;

import com.karnaclinic.entity.Appointment;

import com.karnaclinic.service.AdminConsultationService;

@RestController

@RequestMapping("/api/admin/consultations")

public class AdminConsultationController {

	private final AdminConsultationService adminConsultationService;

	public AdminConsultationController(

			AdminConsultationService adminConsultationService

	) {

		this.adminConsultationService = adminConsultationService;

	}

	/*
	 * |-------------------------------------------------------------------------- |
	 * TODAY ADMIN CONSULTATIONS
	 * |--------------------------------------------------------------------------
	 */

	@GetMapping("/today")

	public List<Appointment> getTodayConsultations() {

		return adminConsultationService.getTodayConsultations();

	}

	/*
	 * |-------------------------------------------------------------------------- |
	 * GET PATIENT DETAILS
	 * |--------------------------------------------------------------------------
	 */

	@GetMapping("/patient/{appointmentId}")

	public Appointment getPatientDetails(

			@PathVariable Long appointmentId

	) {

		return adminConsultationService.getPatientDetails(appointmentId);

	}

	/*
	 * |-------------------------------------------------------------------------- |
	 * COMPLETE ADMIN CONSULTATION
	 * |--------------------------------------------------------------------------
	 */

	@PutMapping("/{appointmentId}/complete")

	public Appointment completeConsultation(

			@PathVariable Long appointmentId

	) {

		return adminConsultationService.completeConsultation(appointmentId);

	}

	/*
	 * |-------------------------------------------------------------------------- |
	 * COMPLETED CONSULTATIONS HISTORY
	 * |--------------------------------------------------------------------------
	 */

	@GetMapping("/completed")

	public List<Appointment> getCompletedConsultations() {

		return adminConsultationService.getCompletedConsultations();

	}

}