package com.karnaclinic.service;

import java.time.LocalDate;
import java.util.List;

import org.springframework.stereotype.Service;

import com.karnaclinic.dto.AppointmentStatsDTO;
import com.karnaclinic.dto.DoctorDashboardDTO;
import com.karnaclinic.entity.Appointment;
import com.karnaclinic.repository.AppointmentRepository;

import lombok.RequiredArgsConstructor;

@Service
@RequiredArgsConstructor
public class AppointmentService {

	private final AppointmentRepository appointmentRepository;

	private final EmailService emailService;

	private final WhatsAppService whatsAppService;

	private final MeetingService meetingService;

	/*
	 * |-------------------------------------------------------------------------- |
	 * SAVE APPOINTMENT
	 * |--------------------------------------------------------------------------
	 */

	public Appointment saveAppointment(Appointment appointment) {

		Appointment savedAppointment = appointmentRepository.save(appointment);

		/*
		 * Generate Jitsi Meeting Link
		 */
		try {

			String appointmentId;

			if (savedAppointment.getAppointmentId() != null && !savedAppointment.getAppointmentId().isBlank()) {

				appointmentId = savedAppointment.getAppointmentId();

			} else {

				appointmentId = "KC-" + savedAppointment.getId();

				savedAppointment.setAppointmentId(appointmentId);
			}

			String meetingLink = meetingService.generateMeetingLink(appointmentId);

			savedAppointment.setMeetingLink(meetingLink);

			savedAppointment = appointmentRepository.save(savedAppointment);

			System.out.println("--------------------------------");
			System.out.println("Jitsi Meeting Created");
			System.out.println(meetingLink);
			System.out.println("--------------------------------");

		} catch (Exception e) {

			System.out.println("Meeting Link Generation Failed");

			e.printStackTrace();

		}

		/*
		 * Email Notifications
		 */
		try {

			emailService.sendAppointmentConfirmation(savedAppointment);

			emailService.sendAdminNotification(savedAppointment);

		} catch (Exception e) {

			System.out.println("Email failed");

		}

		/*
		 * WhatsApp Notifications
		 */
		try {

			whatsAppService.sendAppointmentConfirmation(savedAppointment);

			whatsAppService.sendAdminAppointmentAlert(savedAppointment);

		} catch (Exception e) {

			System.out.println("WhatsApp failed");

		}

		return savedAppointment;

	}

	/*
	 * |-------------------------------------------------------------------------- |
	 * ADMIN DASHBOARD STATS
	 * |--------------------------------------------------------------------------
	 */

	public AppointmentStatsDTO getDashboardStats() {

		long total = appointmentRepository.count();

		long booked = appointmentRepository.countByStatus("BOOKED");

		long completed = appointmentRepository.countByStatus("COMPLETED");

		long cancelled = appointmentRepository.countByStatus("CANCELLED");

		long today = appointmentRepository.countByAppointmentDate(LocalDate.now());

		return new AppointmentStatsDTO(

				total,

				booked,

				completed,

				cancelled,

				today,

				completed

		);

	}

	public List<Appointment> getRecentAppointments() {

		return appointmentRepository.findTop5ByOrderByBookedAtDesc();

	}

	public List<Appointment> getAllAppointments() {

		return appointmentRepository.findAllByOrderByBookedAtDesc();

	}

	public Appointment getAppointmentById(Long id) {

		return appointmentRepository.findById(id).orElseThrow(() -> new RuntimeException("Appointment not found"));

	}

	public Appointment updateAppointmentStatus(Long id, String status) {

		Appointment appointment = getAppointmentById(id);

		appointment.setStatus(status);

		return appointmentRepository.save(appointment);

	}

	public void deleteAppointment(Long id) {

		Appointment appointment = getAppointmentById(id);

		appointmentRepository.delete(appointment);

	}

	/*
	 * |-------------------------------------------------------------------------- |
	 * DOCTOR DASHBOARD
	 * |--------------------------------------------------------------------------
	 */

	public Long getDoctorTodayAppointments(Long doctorId) {

		return appointmentRepository.countByDoctorIdAndAppointmentDate(doctorId, LocalDate.now());

	}

	public Long getDoctorCompletedAppointments(Long doctorId) {

		return appointmentRepository.countByDoctorIdAndStatus(doctorId, "COMPLETED");

	}

	public Long getDoctorTotalAppointments(Long doctorId) {

		return appointmentRepository.countByDoctorId(doctorId);

	}

	public DoctorDashboardDTO getDoctorDashboard(Long doctorId) {

		Long today = getDoctorTodayAppointments(doctorId);

		Long completed = getDoctorCompletedAppointments(doctorId);

		Long total = getDoctorTotalAppointments(doctorId);

		Long upcoming = (long) appointmentRepository
				.findByDoctorIdAndAppointmentDateGreaterThanEqualOrderByAppointmentDateAscSlotAsc(doctorId,
						LocalDate.now())
				.size();

		return new DoctorDashboardDTO(

				today,

				upcoming,

				completed,

				total

		);

	}

	public List<Appointment> getTodayAppointments(Long doctorId) {

		return appointmentRepository.findByDoctorIdAndAppointmentDateOrderBySlotAsc(doctorId, LocalDate.now());

	}

	public List<Appointment> getUpcomingAppointments(Long doctorId) {

		return appointmentRepository.findByDoctorIdAndAppointmentDateGreaterThanEqualOrderByAppointmentDateAscSlotAsc(
				doctorId, LocalDate.now());

	}

	public List<Appointment> getDoctorAppointments(Long doctorId) {

		return appointmentRepository.findByDoctorIdOrderByAppointmentDateAscSlotAsc(doctorId);

	}

	public Appointment getPatientDetails(Long doctorId, Long appointmentId) {

		return appointmentRepository.findByIdAndDoctorId(appointmentId, doctorId)
				.orElseThrow(() -> new RuntimeException("Appointment not found"));

	}

	public Appointment startConsultation(Long doctorId, Long appointmentId) {

		Appointment appointment = getPatientDetails(doctorId, appointmentId);

		appointment.setStatus("IN_PROGRESS");

		return appointmentRepository.save(appointment);

	}

	public Appointment completeConsultation(Long doctorId, Long appointmentId) {

		Appointment appointment = getPatientDetails(doctorId, appointmentId);

		appointment.setStatus("COMPLETED");

		return appointmentRepository.save(appointment);

	}

	public List<Appointment> getAdminTodayAppointments() {

		return appointmentRepository.findByConsultantTypeAndAppointmentDate(

				"ADMIN",

				LocalDate.now()

		);

	}

	public List<Appointment> getAdminUpcomingAppointments() {

		return appointmentRepository.findByConsultantTypeAndAppointmentDateAfter(

				"ADMIN",

				LocalDate.now()

		);

	}

	/*
	 * |-------------------------------------------------------------------------- |
	 * AVAILABLE SLOTS
	 * |--------------------------------------------------------------------------
	 */

	public List<String> getAvailableSlots(Long doctorId, LocalDate appointmentDate) {

		List<Appointment> bookedAppointments = appointmentRepository.findByDoctorIdAndAppointmentDateAndStatus(doctorId,
				appointmentDate, "BOOKED");

		List<String> bookedSlots = bookedAppointments.stream().map(Appointment::getSlot).toList();

		List<String> allSlots = List.of(

				"9:00 AM", "9:30 AM",

				"10:00 AM", "10:30 AM",

				"11:00 AM", "11:30 AM",

				"12:00 PM", "12:30 PM",

				"1:00 PM", "1:30 PM",

				"2:00 PM", "2:30 PM",

				"3:00 PM", "3:30 PM",

				"4:00 PM"

		);

		return allSlots.stream()

				.filter(slot -> !bookedSlots.contains(slot))

				.toList();

	}

}