package com.karnaclinic.repository;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import java.util.List;
import java.time.LocalDate;
import java.util.Optional;

import com.karnaclinic.entity.Appointment;

import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.repository.query.Param;
import jakarta.persistence.LockModeType;

public interface AppointmentRepository extends JpaRepository<Appointment, Long> {

	Optional<Appointment> findByIdAndDoctorId(Long id, Long doctorId);
	
	Optional<Appointment> findByAppointmentId(String appointmentId);
	
	Optional<Appointment> findByRazorpayOrderId(String razorpayOrderId);

	Long countByStatus(String status);

	long countByAppointmentDate(LocalDate appointmentDate);

	@Query("SELECT COUNT(a) FROM Appointment a")
	Long getTotalAppointments();

	List<Appointment> findTop5ByOrderByBookedAtDesc();

	List<Appointment> findAllByOrderByBookedAtDesc();

	@Query(value = """
			SELECT * FROM appointments
			WHERE appointment_date = CURRENT_DATE
			AND status='BOOKED'
			""", nativeQuery = true)
	List<Appointment> findTodayAppointments();
	
	@Lock(LockModeType.PESSIMISTIC_WRITE)
	@Query("SELECT a FROM Appointment a WHERE a.id = :id")
	Optional<Appointment> findByIdForUpdate(
	        @Param("id") Long id
	);

	@Lock(LockModeType.PESSIMISTIC_WRITE)
	@Query("""
	        SELECT a
	        FROM Appointment a
	        WHERE a.razorpayOrderId = :razorpayOrderId
	        """)
	Optional<Appointment> findByRazorpayOrderIdForUpdate(
	        @Param("razorpayOrderId") String razorpayOrderId
	);

	/*
	 * |-------------------------------------------------------------------------- |
	 * DOCTOR APPOINTMENTS
	 * |--------------------------------------------------------------------------
	 */

	List<Appointment> findByDoctorIdOrderByAppointmentDateAscSlotAsc(Long doctorId);

	List<Appointment> findByDoctorIdAndAppointmentDateOrderBySlotAsc(Long doctorId,
			java.time.LocalDate appointmentDate);

	List<Appointment> findByDoctorIdAndAppointmentDateGreaterThanEqualOrderByAppointmentDateAscSlotAsc(Long doctorId,
			LocalDate appointmentDate);

	List<Appointment> findByConsultantTypeAndAppointmentDate(

			String consultantType,

			LocalDate appointmentDate

	);

	List<Appointment> findByStatus(String status);
	
	List<Appointment> findByStatusAndAppointmentDateAndReminderSent(
	        String status,
	        LocalDate appointmentDate,
	        Boolean reminderSent
	);

	List<Appointment> findByDoctorIdAndAppointmentDateAndStatus(Long doctorId, LocalDate appointmentDate,
			String status);

	List<Appointment> findByConsultantTypeAndAppointmentDateAfter(

			String consultantType,

			LocalDate date

	);

	Long countByDoctorId(Long doctorId);

	Long countByDoctorIdAndStatus(Long doctorId, String status);

	Long countByDoctorIdAndAppointmentDate(Long doctorId, java.time.LocalDate appointmentDate);

}