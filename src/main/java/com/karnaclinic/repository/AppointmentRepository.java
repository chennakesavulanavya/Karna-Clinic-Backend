package com.karnaclinic.repository;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import java.util.List;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.Optional;

import com.karnaclinic.entity.Appointment;

import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.repository.query.Param;
import jakarta.persistence.LockModeType;

/**
 * Spring Data JPA repository for CRUD, dashboard aggregation, scheduling, and
 * concurrency-safe payment queries on the {@link Appointment} entity.
 *
 * <p>Architectural role: Data-access layer abstracting SQL generation from
 * {@code AppointmentService}, {@code AppointmentReminderService}, and
 * {@code AdminConsultationService}. Extending {@link JpaRepository} automatically provides
 * standard persistence methods ({@code save}, {@code findById}, {@code deleteById}, etc.).</p>
 */
public interface AppointmentRepository extends JpaRepository<Appointment, Long> {

	/** Scopes a lookup to both appointment primary key and owning doctor ID. */
	Optional<Appointment> findByIdAndDoctorId(Long id, Long doctorId);
	
	/** Finds an appointment by its human-readable unique booking reference (for example, {@code KC-...}). */
	Optional<Appointment> findByAppointmentId(String appointmentId);
	
	/** Looks up an appointment associated with a given Razorpay order ID. */
	Optional<Appointment> findByRazorpayOrderId(String razorpayOrderId);

	/** Counts appointments matching an exact status string for dashboard KPI cards. */
	Long countByStatus(String status);

	/** Counts appointments scheduled on the specified date. */
	long countByAppointmentDate(LocalDate appointmentDate);

	/** Returns total number of appointment rows via explicit JPQL aggregate query. */
	@Query("SELECT COUNT(a) FROM Appointment a")
	Long getTotalAppointments();

	/** Fetches the 5 most recently booked appointments for admin dashboard previews. */
	List<Appointment> findTop5ByOrderByBookedAtDesc();

	/** Fetches all appointments ordered newest-booked first. */
	List<Appointment> findAllByOrderByBookedAtDesc();

	/**
	 * Native SQL query returning today's {@code BOOKED} appointments.
	 *
	 * <p><b>Timezone note:</b> Relies on PostgreSQL's {@code CURRENT_DATE}, which uses the
	 * database session timezone rather than necessarily matching JVM {@code LocalDate.now()}
	 * or {@code Asia/Kolkata}.</p>
	 */
	@Query(value = """
			SELECT * FROM appointments
			WHERE appointment_date = CURRENT_DATE
			AND status='BOOKED'
			""", nativeQuery = true)
	List<Appointment> findTodayAppointments();
	
	/**
	 * Loads an appointment row with a database {@code PESSIMISTIC_WRITE} lock
	 * ({@code SELECT ... FOR UPDATE}). Used inside {@code @Transactional} methods to
	 * prevent duplicate state transitions or duplicate notifications when concurrent
	 * requests touch the same appointment.
	 *
	 * @param id primary key of the appointment
	 * @return locked appointment if found
	 */
	@Lock(LockModeType.PESSIMISTIC_WRITE)
	@Query("SELECT a FROM Appointment a WHERE a.id = :id")
	Optional<Appointment> findByIdForUpdate(
	        @Param("id") Long id
	);

	/**
	 * Loads an appointment by Razorpay order ID with a {@code PESSIMISTIC_WRITE} row lock.
	 * Essential for idempotent payment finalization when Razorpay webhook delivery races
	 * with the client-side booking confirmation request.
	 *
	 * @param razorpayOrderId Razorpay order identifier stored on the appointment
	 * @return locked appointment if found
	 */
	@Lock(LockModeType.PESSIMISTIC_WRITE)
	@Query("""
	        SELECT a
	        FROM Appointment a
	        WHERE a.razorpayOrderId = :razorpayOrderId
	        """)
	Optional<Appointment> findByRazorpayOrderIdForUpdate(
	        @Param("razorpayOrderId") String razorpayOrderId
	);

	/**
	 * Loads an appointment by its unique booking reference with a {@code PESSIMISTIC_WRITE} lock
	 * so concurrent meeting-provisioning requests cannot race on the same appointment.
	 */
	@Lock(LockModeType.PESSIMISTIC_WRITE)
	@Query("SELECT a FROM Appointment a WHERE a.appointmentId = :appointmentId")
	Optional<Appointment> findByAppointmentIdForUpdate(
	        @Param("appointmentId") String appointmentId
	);

	/**
	 * Finds meetings due for creation, retry, expired-lease recovery, or cancellation.
	 *
	 * <p><b>Why explicit null handling matters (GM-CR-06):</b> Non-retryable or exhausted
	 * jobs set {@code meetingNextAttemptAt = NULL} and transition to terminal states
	 * ({@code FAILED_PERMANENT} / {@code CANCEL_FAILED}). Only {@code PENDING} allows a null
	 * timestamp (immediate first attempt); {@code FAILED}, {@code CANCEL_PENDING}, and
	 * {@code IN_PROGRESS} (crashed worker lease) must carry a due timestamp so terminal jobs
	 * are never polled infinitely.</p>
	 */
	@Query("""
	        SELECT a FROM Appointment a
	        WHERE (a.meetingStatus = 'PENDING'
	               AND (a.meetingNextAttemptAt IS NULL OR a.meetingNextAttemptAt <= :now))
	           OR (a.meetingStatus IN ('FAILED', 'CANCEL_PENDING', 'IN_PROGRESS')
	               AND a.meetingNextAttemptAt IS NOT NULL
	               AND a.meetingNextAttemptAt <= :now)
	        ORDER BY a.meetingNextAttemptAt ASC NULLS FIRST, a.id ASC
	        """)
	List<Appointment> findDueMeetingWork(
	        @Param("now") LocalDateTime now
	);

	/**
	 * Finds {@code READY} appointments that have at least one due, non-terminal unsent
	 * notification channel (email or WhatsApp) so {@code MeetingRetryScheduler} retries
	 * only due channels with bounded exponential backoff without calling Google Calendar
	 * again (GM-CR-04, P23-HIGH-04).
	 *
	 * <p><b>Why terminal states are excluded here:</b> {@code SENT}, {@code SKIPPED}, and
	 * {@code FAILED_PERMANENT} never match, guaranteeing exhausted or succeeded channels
	 * are never polled infinitely. {@code IN_PROGRESS} rows with an expired lease timestamp
	 * ARE included so crashed workers recover cleanly on restart (including finalizing a
	 * row stuck at max attempts into {@code FAILED_PERMANENT}).</p>
	 */
	@Query("""
	        SELECT a FROM Appointment a
	        WHERE a.meetingStatus = 'READY'
	          AND a.meetingLink IS NOT NULL
	          AND a.status NOT IN ('CANCELLED', 'COMPLETED')
	          AND (
	            (a.emailMeetingLinkSent = false
	              AND (
	                (a.emailNotifyStatus = 'PENDING'
	                  AND (a.emailNotifyNextAttemptAt IS NULL OR a.emailNotifyNextAttemptAt <= :now))
	                OR (a.emailNotifyStatus IN ('FAILED', 'IN_PROGRESS')
	                  AND a.emailNotifyNextAttemptAt IS NOT NULL
	                  AND a.emailNotifyNextAttemptAt <= :now)
	              ))
	            OR (a.whatsappMeetingLinkSent = false
	              AND (
	                (a.whatsappNotifyStatus = 'PENDING'
	                  AND (a.whatsappNotifyNextAttemptAt IS NULL OR a.whatsappNotifyNextAttemptAt <= :now))
	                OR (a.whatsappNotifyStatus IN ('FAILED', 'IN_PROGRESS')
	                  AND a.whatsappNotifyNextAttemptAt IS NOT NULL
	                  AND a.whatsappNotifyNextAttemptAt <= :now)
	              ))
	          )
	        ORDER BY a.id ASC
	        """)
	List<Appointment> findReadyWithUnsentNotifications(
	        @Param("now") LocalDateTime now
	);

	/*
	 * |-------------------------------------------------------------------------- |
	 * DOCTOR APPOINTMENTS
	 * |--------------------------------------------------------------------------
	 */

	/** Returns all appointments for a doctor ordered chronologically by date and slot. */
	List<Appointment> findByDoctorIdOrderByAppointmentDateAscSlotAsc(Long doctorId);

	/** Returns a doctor's schedule for one specific date ordered by slot. */
	List<Appointment> findByDoctorIdAndAppointmentDateOrderBySlotAsc(Long doctorId,
			java.time.LocalDate appointmentDate);

	/** Returns a doctor's appointments from the given date onward (inclusive). */
	List<Appointment> findByDoctorIdAndAppointmentDateGreaterThanEqualOrderByAppointmentDateAscSlotAsc(Long doctorId,
			LocalDate appointmentDate);

	/** Fetches appointments matching a consultant type on a specific date. */
	List<Appointment> findByConsultantTypeAndAppointmentDate(

			String consultantType,

			LocalDate appointmentDate

	);

	/** Returns appointments matching an explicit date and status (clinic timezone safe). */
	List<Appointment> findByAppointmentDateAndStatus(LocalDate appointmentDate, String status);

	/** Filters appointments by lifecycle status string. */
	List<Appointment> findByStatus(String status);
	
	/**
	 * Polled by {@code AppointmentReminderService} to locate appointments eligible for
	 * upcoming-consultation reminders (matching status, date, and {@code reminderSent = false}).
	 */
	List<Appointment> findByStatusAndAppointmentDateAndReminderSent(
	        String status,
	        LocalDate appointmentDate,
	        Boolean reminderSent
	);

	/** Used for slot availability checks by filtering a doctor's date by status. */
	List<Appointment> findByDoctorIdAndAppointmentDateAndStatus(Long doctorId, LocalDate appointmentDate,
			String status);

	/** Used for slot availability checks across all slot-blocking lifecycle states (P25-HIGH-02). */
	List<Appointment> findByDoctorIdAndAppointmentDateAndStatusIn(
			Long doctorId,
			LocalDate appointmentDate,
			List<String> statuses);

	/** Checks whether any active reservation already claims {@code (doctorId, date, slot)}. */
	@Query("""
	        SELECT COUNT(a) > 0
	        FROM Appointment a
	        WHERE a.doctorId = :doctorId
	          AND a.appointmentDate = :appointmentDate
	          AND a.slot = :slot
	          AND a.status IN :statuses
	        """)
	boolean existsActiveBookingForSlot(
			@Param("doctorId") Long doctorId,
			@Param("appointmentDate") LocalDate appointmentDate,
			@Param("slot") String slot,
			@Param("statuses") List<String> statuses);

	/**
	 * Checks whether any OTHER active appointment already claims {@code (doctorId, date, slot)}
	 * (used during rescheduling and reopening cancelled appointments — P26R-HIGH-01).
	 */
	@Query("""
	        SELECT COUNT(a) > 0
	        FROM Appointment a
	        WHERE a.doctorId = :doctorId
	          AND a.appointmentDate = :appointmentDate
	          AND a.slot = :slot
	          AND a.status IN :statuses
	          AND a.id <> :excludeId
	        """)
	boolean existsActiveBookingForSlotExcludingId(
			@Param("doctorId") Long doctorId,
			@Param("appointmentDate") LocalDate appointmentDate,
			@Param("slot") String slot,
			@Param("statuses") List<String> statuses,
			@Param("excludeId") Long excludeId);

	/** Fetches upcoming appointments for a consultant type strictly after the given date. */
	List<Appointment> findByConsultantTypeAndAppointmentDateAfter(

			String consultantType,

			LocalDate date

	);

	/** Counts total appointments assigned to a doctor. */
	Long countByDoctorId(Long doctorId);

	/** Counts a doctor's appointments in a specific status. */
	Long countByDoctorIdAndStatus(Long doctorId, String status);

	/** Counts a doctor's appointments scheduled on a specific date. */
	Long countByDoctorIdAndAppointmentDate(Long doctorId, java.time.LocalDate appointmentDate);

}