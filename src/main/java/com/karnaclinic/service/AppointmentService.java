package com.karnaclinic.service;

import java.time.Clock;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import com.karnaclinic.dto.AppointmentStatsDTO;
import com.karnaclinic.dto.DoctorDashboardDTO;
import com.karnaclinic.entity.Appointment;
import com.karnaclinic.entity.Doctor;
import com.karnaclinic.entity.MeetingStatus;
import com.karnaclinic.repository.AppointmentRepository;
import com.karnaclinic.repository.DoctorRepository;

import lombok.RequiredArgsConstructor;

/**
 * Core business-logic service managing the full appointment lifecycle: creation, idempotent
 * payment finalization, Google Meet provisioning coordination, notification dispatch, admin/doctor
 * dashboard analytics, consultation status transitions, and slot availability checks.
 *
 * <p>Architectural role: Service layer coordinating {@link AppointmentRepository} with
 * {@link EmailService}, {@link WhatsAppService}, and {@link MeetingService} via Lombok
 * constructor injection.</p>
 *
 * <p><b>Key behavioral notes:</b></p>
 * <ul>
 *   <li>{@link #saveAppointment(Appointment)} rejects client-supplied payment/status/meeting
 *       fields, validates doctor/fee/slot authoritatively, and serializes concurrent bookings
 *       with a {@code PESSIMISTIC_WRITE} lock on the parent {@link Doctor} row.</li>
 *   <li>Dashboard date helpers ({@link #getDoctorTodayAppointments}, {@link #getTodayAppointments},
 *       {@link #getUpcomingAppointments}) still use JVM default {@code LocalDate.now()}, unlike
 *       {@link #validateAndNormalizeSlot} and {@link #getAvailableSlots} which explicitly use
 *       {@code Asia/Kolkata}.</li>
 *   <li>{@link #getAvailableSlots} excludes all slot-blocking statuses ({@code BOOKED},
 *       {@code IN_PROGRESS}, {@code COMPLETED}) and returns empty for inactive/unavailable doctors.</li>
 * </ul>
 */
@Service
public class AppointmentService {

	private static final Logger log = LoggerFactory.getLogger(AppointmentService.class);

	public static final ZoneId CLINIC_ZONE = ZoneId.of("Asia/Kolkata");
	public static final List<String> CLINIC_SLOTS = List.of(
			"9:00 AM", "9:30 AM",
			"10:00 AM", "10:30 AM",
			"11:00 AM", "11:30 AM",
			"12:00 PM", "12:30 PM",
			"1:00 PM", "1:30 PM",
			"2:00 PM", "2:30 PM",
			"3:00 PM", "3:30 PM",
			"4:00 PM"
	);
	public static final List<String> SLOT_BLOCKING_STATUSES = List.of(
			"BOOKED", "IN_PROGRESS", "COMPLETED"
	);
	public static final Set<String> ALLOWED_APPOINTMENT_STATUSES = Set.of(
			"PENDING_PAYMENT", "BOOKED", "IN_PROGRESS", "COMPLETED", "CANCELLED"
	);
	private static final DateTimeFormatter SLOT_TIME_FORMATTER =
			DateTimeFormatter.ofPattern("h:mm a", Locale.ENGLISH);

	private final AppointmentRepository appointmentRepository;

	private final EmailService emailService;

	private final WhatsAppService whatsAppService;

	private final MeetingService meetingService;

	private final MeetingAccessService meetingAccessService;

	private final DoctorRepository doctorRepository;

	private final PlatformTransactionManager transactionManager;

	private final Clock clock;

	@Autowired
	public AppointmentService(
			AppointmentRepository appointmentRepository,
			EmailService emailService,
			WhatsAppService whatsAppService,
			MeetingService meetingService,
			MeetingAccessService meetingAccessService,
			DoctorRepository doctorRepository,
			PlatformTransactionManager transactionManager) {
		this(
				appointmentRepository,
				emailService,
				whatsAppService,
				meetingService,
				meetingAccessService,
				doctorRepository,
				transactionManager,
				Clock.systemUTC());
	}

	/** Package-private constructor allowing deterministic clock control in unit tests. */
	AppointmentService(
			AppointmentRepository appointmentRepository,
			EmailService emailService,
			WhatsAppService whatsAppService,
			MeetingService meetingService,
			MeetingAccessService meetingAccessService,
			DoctorRepository doctorRepository,
			PlatformTransactionManager transactionManager,
			Clock clock) {
		this.appointmentRepository = appointmentRepository;
		this.emailService = emailService;
		this.whatsAppService = whatsAppService;
		this.meetingService = meetingService;
		this.meetingAccessService = meetingAccessService;
		this.doctorRepository = doctorRepository;
		this.transactionManager = transactionManager;
		this.clock = clock != null ? clock : Clock.systemUTC();
	}

	/**
	 * Resolves and validates the authoritative {@link Doctor} record and fee server-side.
	 *
	 * <p><b>Fail-closed rule (P23-CRIT-02):</b> Never converts a missing, nonexistent,
	 * inactive, or unavailable doctor ID into a zero-fee appointment. Zero-fee bookings
	 * are allowed <b>only</b> when an existing, active, available doctor explicitly has
	 * {@code consultationFee == 0.0}.</p>
	 */
	public Doctor resolveValidatedDoctor(Long doctorId) {
		if (doctorId == null) {
			throw new IllegalArgumentException("A valid doctor ID is required.");
		}
		Doctor doctor = doctorRepository.findById(doctorId)
				.orElseThrow(() -> new IllegalArgumentException("Selected doctor was not found."));
		if (!Boolean.TRUE.equals(doctor.getActive())) {
			throw new IllegalArgumentException("Selected doctor account is inactive.");
		}
		if (!Boolean.TRUE.equals(doctor.getAvailable())) {
			throw new IllegalArgumentException("Selected doctor is currently unavailable.");
		}
		if (doctor.getConsultationFee() == null || doctor.getConsultationFee() < 0) {
			throw new IllegalArgumentException("Doctor consultation fee is not configured.");
		}
		return doctor;
	}

	/** Returns the authoritative whole-INR fee for a validated active/available doctor. */
	public int resolveAuthoritativeFee(Long doctorId) {
		return (int) Math.round(resolveValidatedDoctor(doctorId).getConsultationFee());
	}

	/** Rejects any client-supplied server-managed identifier, payment, or meeting field. */
	public void rejectServerManagedCreateFields(
			Long id,
			String appointmentId,
			String razorpayOrderId,
			String paymentId,
			String paymentStatus,
			String status,
			String meetingLink,
			String meetingStatus,
			String meetingProvider,
			String meetingRequestId,
			String meetingAccessToken,
			String googleEventId) {
		if (id != null) {
			throw new IllegalArgumentException("Client cannot supply an existing appointment ID.");
		}
		if (appointmentId != null && !appointmentId.isBlank()) {
			throw new IllegalArgumentException("Client cannot supply an appointment reference ID.");
		}
		if (razorpayOrderId != null && !razorpayOrderId.isBlank()) {
			throw new IllegalArgumentException("Client cannot supply a Razorpay order ID.");
		}
		if (paymentId != null && !paymentId.isBlank()) {
			throw new IllegalArgumentException("Client cannot supply a payment ID.");
		}
		if (paymentStatus != null && !paymentStatus.isBlank()
				&& !"PENDING_PAYMENT".equalsIgnoreCase(paymentStatus.trim())) {
			throw new IllegalArgumentException("Client cannot supply payment status directly.");
		}
		if (status != null && !status.isBlank()
				&& !"PENDING_PAYMENT".equalsIgnoreCase(status.trim())) {
			throw new IllegalArgumentException("Client cannot supply appointment status directly.");
		}
		if (meetingLink != null && !meetingLink.isBlank()) {
			throw new IllegalArgumentException("Client cannot supply a meeting link.");
		}
		if (meetingStatus != null && !meetingStatus.isBlank()) {
			throw new IllegalArgumentException("Client cannot supply a meeting status.");
		}
		if (meetingProvider != null && !meetingProvider.isBlank()) {
			throw new IllegalArgumentException("Client cannot supply a meeting provider.");
		}
		if (meetingRequestId != null && !meetingRequestId.isBlank()) {
			throw new IllegalArgumentException("Client cannot supply a meeting request ID.");
		}
		if (meetingAccessToken != null && !meetingAccessToken.isBlank()) {
			throw new IllegalArgumentException("Client cannot supply a meeting access token.");
		}
		if (googleEventId != null && !googleEventId.isBlank()) {
			throw new IllegalArgumentException("Client cannot supply a Google Calendar event ID.");
		}
	}

	/**
	 * Attaches uploaded medical report filenames to an existing appointment after the caller
	 * has been authorized (owning patient capability token, owning doctor, or admin).
	 */
	public Appointment updateMedicalReports(Long appointmentId, String medicalReports) {
		Appointment existing = getAppointmentById(appointmentId);
		existing.setMedicalReports(medicalReports != null ? medicalReports.trim() : "");
		return appointmentRepository.save(existing);
	}

	/*
	 * |--------------------------------------------------------------------------
	 * SAVE APPOINTMENT
	 * |--------------------------------------------------------------------------
	 */

	/**
	 * Strips any client-supplied meeting lifecycle fields before persistence so browsers
	 * cannot spoof or overwrite server-managed Google Meet URLs, event IDs, or retry state.
	 */
	private void applyServerControlledMeetingFields(Appointment target, Appointment existing) {
		if (existing != null) {
			target.setGoogleEventId(existing.getGoogleEventId());
			target.setMeetingLink(existing.getMeetingLink());
			target.setMeetingProvider(existing.getMeetingProvider());
			target.setMeetingStatus(existing.getMeetingStatus());
			target.setMeetingRequestId(existing.getMeetingRequestId());
			target.setMeetingAttempts(existing.getMeetingAttempts());
			target.setMeetingNextAttemptAt(existing.getMeetingNextAttemptAt());
			target.setMeetingErrorCode(existing.getMeetingErrorCode());
			target.setConfirmationSent(existing.getConfirmationSent());
			target.setMeetingLinkSent(existing.getMeetingLinkSent());
			target.setEmailMeetingLinkSent(existing.getEmailMeetingLinkSent());
			target.setEmailNotifyStatus(existing.getEmailNotifyStatus());
			target.setEmailNotifyAttempts(existing.getEmailNotifyAttempts());
			target.setEmailNotifyNextAttemptAt(existing.getEmailNotifyNextAttemptAt());
			target.setEmailNotifyErrorCode(existing.getEmailNotifyErrorCode());
			target.setWhatsappMeetingLinkSent(existing.getWhatsappMeetingLinkSent());
			target.setWhatsappNotifyStatus(existing.getWhatsappNotifyStatus());
			target.setWhatsappNotifyAttempts(existing.getWhatsappNotifyAttempts());
			target.setWhatsappNotifyNextAttemptAt(existing.getWhatsappNotifyNextAttemptAt());
			target.setWhatsappNotifyErrorCode(existing.getWhatsappNotifyErrorCode());
		} else {
			target.setGoogleEventId(null);
			target.setMeetingLink(null);
			target.setMeetingProvider(MeetingStatus.PROVIDER_GOOGLE_MEET);
			target.setMeetingStatus(MeetingStatus.NOT_REQUIRED);
			target.setMeetingRequestId(null);
			target.setMeetingAttempts(0);
			target.setMeetingNextAttemptAt(null);
			target.setMeetingErrorCode(null);
			target.setConfirmationSent(false);
			meetingService.resetNotificationDeliveryState(target);
		}
	}

	/**
	 * Validates booking date and slot against the authoritative clinic schedule
	 * ({@code Asia/Kolkata} timezone, 9:00 AM–4:00 PM in 30-minute increments).
	 * Rejects past dates, invalid slot labels, and elapsed same-day slots (P25-HIGH-02).
	 */
	public String validateAndNormalizeSlot(LocalDate appointmentDate, String rawSlot) {
		return validateAndNormalizeSlot(appointmentDate, rawSlot, clock);
	}

	/**
	 * Shared static slot/date validator reused by {@code AppointmentService} and
	 * {@code MeetingService#rescheduleMeeting} to prevent circular Spring dependencies
	 * while guaranteeing identical {@code Asia/Kolkata} schedule enforcement (P26R-HIGH-01).
	 */
	public static String validateAndNormalizeSlot(LocalDate appointmentDate, String rawSlot, Clock clock) {
		if (appointmentDate == null) {
			throw new IllegalArgumentException("Appointment date is required.");
		}
		Clock effectiveClock = clock != null ? clock : Clock.systemUTC();
		LocalDate todayIst = LocalDate.now(effectiveClock.withZone(CLINIC_ZONE));
		if (appointmentDate.isBefore(todayIst)) {
			throw new IllegalArgumentException("Appointment date cannot be in the past.");
		}
		if (rawSlot == null || rawSlot.isBlank()) {
			throw new IllegalArgumentException("Appointment slot is required.");
		}
		String trimmed = rawSlot.trim();
		String matchedSlot = CLINIC_SLOTS.stream()
				.filter(s -> s.equalsIgnoreCase(trimmed))
				.findFirst()
				.orElseThrow(() -> new IllegalArgumentException("Selected time slot is not valid."));

		if (appointmentDate.equals(todayIst)) {
			LocalTime slotTime = LocalTime.parse(matchedSlot, SLOT_TIME_FORMATTER);
			LocalTime nowIst = LocalTime.now(effectiveClock.withZone(CLINIC_ZONE));
			if (!slotTime.isAfter(nowIst)) {
				throw new IllegalArgumentException("Selected time slot has already passed.");
			}
		}
		return matchedSlot;
	}

	/**
	 * Creates a brand-new {@link Appointment} with a server-generated unique reference ID,
	 * validates date/slot/doctor/fee fail-closed, serializes concurrent slot claims with a
	 * {@code PESSIMISTIC_WRITE} lock on the parent {@link Doctor} row, and enqueues Google
	 * Meet creation <b>outside</b> the DB transaction ONLY for genuinely zero-fee bookings.
	 *
	 * <p><b>Strict public-create invariants (P23-CRIT-01, P23-CRIT-02, P25-HIGH-02):</b></p>
	 * <ul>
	 *   <li>Never updates or overwrites an existing appointment by {@code id} or
	 *       {@code razorpayOrderId} — rejects any supplied identifier or order ID.</li>
	 *   <li>Rejects client-supplied {@code paymentStatus=SUCCESS/PAID}, {@code status},
	 *       {@code meetingLink}, {@code meetingStatus}, or capability tokens.</li>
	 *   <li>Rejects {@code null}, nonexistent, inactive, or unavailable {@code doctorId}s,
	 *       past dates/elapsed slots, invalid slot labels, and already-booked slots before
	 *       persisting anything or calling Google/Brevo/WhatsApp.</li>
	 * </ul>
	 */
	public Appointment saveAppointment(Appointment appointment) {
		if (appointment == null) {
			throw new IllegalArgumentException("Appointment payload is required.");
		}

		// Reject any attempt to reuse an existing record, order ID, or spoofed server field.
		rejectServerManagedCreateFields(
				appointment.getId(),
				appointment.getAppointmentId(),
				appointment.getRazorpayOrderId(),
				appointment.getPaymentId(),
				appointment.getPaymentStatus(),
				appointment.getStatus(),
				appointment.getMeetingLink(),
				appointment.getMeetingStatus(),
				appointment.getMeetingProvider(),
				appointment.getMeetingRequestId(),
				null,
				appointment.getGoogleEventId());

		// Validate date & authoritative slot allowlist (Asia/Kolkata) before touching DB.
		String normalizedSlot = validateAndNormalizeSlot(
				appointment.getAppointmentDate(),
				appointment.getSlot());

		// Fail-closed doctor validation & authoritative fee lookup BEFORE any DB write.
		Doctor preValidatedDoctor = resolveValidatedDoctor(appointment.getDoctorId());

		TransactionTemplate tx = new TransactionTemplate(transactionManager);
		record SaveOutcome(Appointment saved, boolean shouldProvisionMeeting) {}

		SaveOutcome outcome = tx.execute(status -> {
			// Lock the existing parent Doctor row to serialize concurrent empty-slot inserts
			// across multiple JVM instances (prevents phantom-insert double booking).
			Doctor doctor = doctorRepository.findByIdForUpdate(preValidatedDoctor.getId())
					.orElseThrow(() -> new IllegalArgumentException("Selected doctor was not found."));
			if (!Boolean.TRUE.equals(doctor.getActive())) {
				throw new IllegalArgumentException("Selected doctor account is inactive.");
			}
			if (!Boolean.TRUE.equals(doctor.getAvailable())) {
				throw new IllegalArgumentException("Selected doctor is currently unavailable.");
			}
			if (doctor.getConsultationFee() == null || doctor.getConsultationFee() < 0) {
				throw new IllegalArgumentException("Doctor consultation fee is not configured.");
			}
			int authoritativeFee = (int) Math.round(doctor.getConsultationFee());

			if (appointmentRepository.existsActiveBookingForSlot(
					doctor.getId(),
					appointment.getAppointmentDate(),
					normalizedSlot,
					SLOT_BLOCKING_STATUSES)) {
				throw new IllegalStateException("Selected time slot is already booked.");
			}

			// Always force fresh server-controlled fields and a new unpredictable appointment reference.
			applyServerControlledMeetingFields(appointment, null);
			appointment.setId(null);
			appointment.setAppointmentId("KC-" + java.util.UUID.randomUUID().toString()
					.replace("-", "").substring(0, 12).toUpperCase());
			appointment.setSlot(normalizedSlot);
			appointment.setDoctorId(doctor.getId());
			appointment.setDoctorName(doctor.getFullName());
			appointment.setSpecialization(doctor.getSpecialization());
			appointment.setPaymentAmount(authoritativeFee);
			appointment.setPaymentId(null);
			appointment.setRazorpayOrderId(null);
			appointment.setRazorpayOrderStatus("NONE");
			appointment.setRazorpayOrderLeaseUntil(null);
			appointment.setBookedAt(LocalDateTime.now(clock.withZone(CLINIC_ZONE)));
			appointment.setReminderSent(false);

			boolean shouldProvisionMeeting = false;
			if (authoritativeFee == 0) {
				// Allowed ONLY when an active, available doctor explicitly has fee == 0.0.
				appointment.setPaymentStatus("NOT_REQUIRED");
				appointment.setStatus("BOOKED");
				shouldProvisionMeeting = true;
			} else {
				appointment.setPaymentStatus("PENDING_PAYMENT");
				appointment.setStatus("PENDING_PAYMENT");
			}

			Appointment savedAppointment = appointmentRepository.save(appointment);

			if (shouldProvisionMeeting) {
				meetingService.enqueueMeetingCreation(savedAppointment);
				savedAppointment.setConfirmationSent(false);
				savedAppointment.setMeetingLinkSent(false);
				savedAppointment.setEmailMeetingLinkSent(false);
				savedAppointment.setWhatsappMeetingLinkSent(false);
				savedAppointment = appointmentRepository.save(savedAppointment);
			}

			return new SaveOutcome(savedAppointment, shouldProvisionMeeting);
		});

		Appointment savedAppointment = outcome.saved();
		if (!outcome.shouldProvisionMeeting()) {
			return savedAppointment;
		}

		return finalizePostPaymentMeetingAndNotifications(savedAppointment);
	}

	/**
	 * Runs outside any DB lock: provisions the Google Meet room and sends honest
	 * confirmation notifications. When Meet succeeds immediately, {@link MeetingService}
	 * dispatches both email and WhatsApp containing the verified Meet URL; when Meet is
	 * still pending/failed, only honest email booking confirmation is sent (no fake link)
	 * and WhatsApp waits for {@code MeetingRetryScheduler} to succeed.
	 */
	private Appointment finalizePostPaymentMeetingAndNotifications(Appointment savedAppointment) {
		Appointment updated = savedAppointment;
		try {
			updated = meetingService.provisionMeetingForAppointment(savedAppointment.getId());
		} catch (Exception e) {
			log.warn(
					"Immediate Google Meet provisioning failed for appointmentId={} (retry scheduler will continue): errorType={}",
					savedAppointment.getAppointmentId(),
					e.getClass().getSimpleName());
		}

		boolean hasValidMeeting = meetingAccessService.hasJoinableMeeting(updated);

		if (!hasValidMeeting && !Boolean.TRUE.equals(updated.getConfirmationSent())) {
			try {
				emailService.sendAppointmentConfirmation(updated);
				emailService.sendAdminNotification(updated);
			} catch (Exception e) {
				log.warn(
						"Confirmation email failed for appointmentId={}: errorType={}",
						updated.getAppointmentId(),
						e.getClass().getSimpleName());
			}
		}

		if (!Boolean.TRUE.equals(updated.getConfirmationSent())) {
			updated.setConfirmationSent(true);
			updated = appointmentRepository.save(updated);
		}

		return updated;
	}

	/*
	 * |--------------------------------------------------------------------------
	 * MARK PAYMENT SUCCESSFUL
	 * |--------------------------------------------------------------------------
	 */

	/**
	 * Idempotently finalizes payment for an appointment matched by {@code razorpayOrderId}
	 * (called by {@code RazorpayService#processWebhook} on {@code payment.captured}).
	 *
	 * <p>Acquires a short {@code PESSIMISTIC_WRITE} lock inside {@link TransactionTemplate}
	 * to transition payment state and enqueue Google Meet creation atomically, then calls
	 * Google Calendar outside the lock.</p>
	 *
	 * @param razorpayOrderId Razorpay order identifier stored on the appointment
	 * @param paymentId captured Razorpay payment identifier
	 * @return updated (or already-processed) {@link Appointment}
	 */
	public Appointment markPaymentSuccessful(
			String razorpayOrderId,
			String paymentId) {
		TransactionTemplate tx = new TransactionTemplate(transactionManager);

		record PaymentOutcome(Appointment appointment, boolean newlyPaid) {}

		PaymentOutcome outcome = tx.execute(status -> {
			Appointment appointment = appointmentRepository
					.findByRazorpayOrderIdForUpdate(razorpayOrderId)
					.orElseThrow(() -> new RuntimeException(
							"Appointment not found for Razorpay order: " + razorpayOrderId));

			// Re-check cancellation inside the PESSIMISTIC_WRITE transaction so a late
			// payment.captured webhook can NEVER revive an appointment cancelled concurrently (P26BR-HIGH-02).
			if ("CANCELLED".equalsIgnoreCase(appointment.getStatus())) {
				log.warn(
						"Payment finalization skipped for cancelled appointment: appointmentId={}",
						appointment.getAppointmentId());
				return new PaymentOutcome(appointment, false);
			}

			boolean alreadySuccessful = "SUCCESS".equalsIgnoreCase(appointment.getPaymentStatus())
					|| "PAID".equalsIgnoreCase(appointment.getPaymentStatus())
					|| "NOT_REQUIRED".equalsIgnoreCase(appointment.getPaymentStatus());

			if (alreadySuccessful) {
				log.info(
						"Payment already processed for appointment: appointmentId={}",
						appointment.getAppointmentId());
				return new PaymentOutcome(appointment, false);
			}

			appointment.setPaymentStatus("SUCCESS");
			appointment.setPaymentId(paymentId);
			appointment.setStatus("BOOKED");
			if (appointment.getAppointmentId() == null || appointment.getAppointmentId().isBlank()) {
				appointment.setAppointmentId("KC-" + appointment.getId());
			}
			meetingService.enqueueMeetingCreation(appointment);
			appointment.setConfirmationSent(false);
			appointment.setMeetingLinkSent(false);
			appointment.setEmailMeetingLinkSent(false);
			appointment.setWhatsappMeetingLinkSent(false);

			return new PaymentOutcome(appointmentRepository.save(appointment), true);
		});

		if (!outcome.newlyPaid()) {
			return outcome.appointment();
		}

		return finalizePostPaymentMeetingAndNotifications(outcome.appointment());
	}

	/*
	 * |--------------------------------------------------------------------------
	 * ADMIN DASHBOARD STATS
	 * |--------------------------------------------------------------------------
	 */

    /**
     * Aggregates clinic-wide appointment counts for the Admin Dashboard.
     * Note: passes {@code completed} for both {@code completedAppointments} and
     * {@code completedConsultations}, and uses JVM default {@code LocalDate.now()}.
     */
	public AppointmentStatsDTO getDashboardStats() {

		long total =
				appointmentRepository.count();

		long booked =
				appointmentRepository.countByStatus(
						"BOOKED"
				);

		long completed =
				appointmentRepository.countByStatus(
						"COMPLETED"
				);

		long cancelled =
				appointmentRepository.countByStatus(
						"CANCELLED"
				);

		long today =
				appointmentRepository.countByAppointmentDate(
						LocalDate.now()
				);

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

		return appointmentRepository
				.findTop5ByOrderByBookedAtDesc();
	}

	public List<Appointment> getAllAppointments() {

		return appointmentRepository
				.findAllByOrderByBookedAtDesc();
	}

	public Appointment getAppointmentById(Long id) {

		return appointmentRepository
				.findById(id)
				.orElseThrow(() ->
						new RuntimeException(
								"Appointment not found"
						)
				);
	}

	/**
	 * Updates an appointment's lifecycle status with explicit allowlist validation,
	 * transition rules, and locked slot-conflict checks when reopening a cancelled
	 * reservation back into an active slot-blocking state (P26R-HIGH-01).
	 */
	public Appointment updateAppointmentStatus(
			Long id,
			String status) {

		if (status == null || status.isBlank()) {
			throw new IllegalArgumentException("Appointment status is required.");
		}
		String targetStatus = status.trim().toUpperCase(Locale.ENGLISH);
		if (!ALLOWED_APPOINTMENT_STATUSES.contains(targetStatus)) {
			throw new IllegalArgumentException("Invalid appointment status.");
		}

		boolean targetIsSlotBlocking = SLOT_BLOCKING_STATUSES.contains(targetStatus);
		// Pre-read doctorId unlocked when transitioning into a slot-blocking state so global
		// lock order stays Doctor -> Appointment (consistent with createAppointment,
		// rescheduleMeeting, and reassignAppointment, P3513-MED-02).
		Long expectedDoctorId = null;
		if (targetIsSlotBlocking) {
			Appointment snapshot = appointmentRepository.findById(id)
					.orElseThrow(() -> new com.karnaclinic.exception.ResourceNotFoundException("Appointment not found"));
			expectedDoctorId = snapshot.getDoctorId();
		}
		final Long lockDoctorId = expectedDoctorId;

		TransactionTemplate tx = new TransactionTemplate(transactionManager);
		record StatusUpdateOutcome(Appointment saved, boolean cancelMeeting) {}

		StatusUpdateOutcome outcome = tx.execute(txStatus -> {
			Doctor lockedDoctor = null;
			if (targetIsSlotBlocking && lockDoctorId != null) {
				lockedDoctor = doctorRepository.findByIdForUpdate(lockDoctorId)
						.orElseThrow(() -> new IllegalArgumentException("Selected doctor was not found."));
			}

			Appointment appointment = appointmentRepository.findByIdForUpdate(id)
					.orElseThrow(() -> new com.karnaclinic.exception.ResourceNotFoundException("Appointment not found"));

			if (targetIsSlotBlocking && !Objects.equals(lockDoctorId, appointment.getDoctorId())) {
				throw new IllegalStateException(
						"Appointment doctor assignment changed concurrently. Please refresh and retry.");
			}

			String currentStatus = appointment.getStatus() != null
					? appointment.getStatus().trim().toUpperCase(Locale.ENGLISH)
					: "";

			if (currentStatus.equals(targetStatus)) {
				return new StatusUpdateOutcome(appointment, false);
			}

			// Reject nonsensical terminal transitions.
			if ("CANCELLED".equals(currentStatus)
					&& ("IN_PROGRESS".equals(targetStatus) || "COMPLETED".equals(targetStatus))) {
				throw new IllegalStateException("Cancelled appointments cannot move to " + targetStatus + ".");
			}
			if ("COMPLETED".equals(currentStatus)
					&& ("PENDING_PAYMENT".equals(targetStatus)
							|| "BOOKED".equals(targetStatus)
							|| "IN_PROGRESS".equals(targetStatus))) {
				throw new IllegalStateException("Completed appointments cannot revert to " + targetStatus + ".");
			}

			// Reopening a cancelled/unbooked appointment into an active slot-blocking state
			// MUST validate date/slot + verify locked parent Doctor row + confirm slot exclusivity.
			boolean becomingSlotBlocking = SLOT_BLOCKING_STATUSES.contains(targetStatus)
					&& !SLOT_BLOCKING_STATUSES.contains(currentStatus);
			if (becomingSlotBlocking) {
				String normalizedSlot = validateAndNormalizeSlot(
						appointment.getAppointmentDate(), appointment.getSlot(), clock);
				// lockedDoctor is guaranteed non-null whenever lockDoctorId is non-null; the
				// earlier Objects.equals check ensures appointment.getDoctorId() did not change.
				if (lockedDoctor == null) {
					throw new IllegalArgumentException("Selected doctor was not found.");
				}
				Doctor doctor = lockedDoctor;
				if (!Boolean.TRUE.equals(doctor.getActive())) {
					throw new IllegalArgumentException("Selected doctor account is inactive.");
				}
				if (!Boolean.TRUE.equals(doctor.getAvailable())) {
					throw new IllegalArgumentException("Selected doctor is currently unavailable.");
				}
				if (appointmentRepository.existsActiveBookingForSlotExcludingId(
						doctor.getId(),
						appointment.getAppointmentDate(),
						normalizedSlot,
						SLOT_BLOCKING_STATUSES,
						appointment.getId())) {
					throw new IllegalStateException("Selected time slot is already booked.");
				}
				appointment.setSlot(normalizedSlot);
			}

			appointment.setStatus(targetStatus);
			boolean shouldCancelMeeting = "CANCELLED".equals(targetStatus);
			if (shouldCancelMeeting) {
				// Clear the public link immediately and mark Calendar deletion for retryable execution.
				meetingService.scheduleCancellation(appointment);
			}
			return new StatusUpdateOutcome(appointmentRepository.save(appointment), shouldCancelMeeting);
		});

		if (outcome.cancelMeeting()) {
			try {
				return meetingService.cancelMeetingForAppointment(outcome.saved().getId());
			} catch (Exception e) {
				log.warn(
						"Google Meet cancellation deferred for appointmentId={}: errorType={}",
						outcome.saved().getAppointmentId(),
						e.getClass().getSimpleName());
				return outcome.saved();
			}
		}

		return outcome.saved();
	}

	public void deleteAppointment(Long id) {

		Appointment appointment =
				getAppointmentById(id);

		appointmentRepository.delete(
				appointment
		);
	}

	/*
	 * |--------------------------------------------------------------------------
	 * DOCTOR DASHBOARD
	 * |--------------------------------------------------------------------------
	 */

	public Long getDoctorTodayAppointments(
			Long doctorId) {

		return appointmentRepository
				.countByDoctorIdAndAppointmentDate(
						doctorId,
						LocalDate.now()
				);
	}

	public Long getDoctorCompletedAppointments(
			Long doctorId) {

		return appointmentRepository
				.countByDoctorIdAndStatus(
						doctorId,
						"COMPLETED"
				);
	}

	public Long getDoctorTotalAppointments(
			Long doctorId) {

		return appointmentRepository
				.countByDoctorId(
						doctorId
				);
	}

	public DoctorDashboardDTO getDoctorDashboard(
			Long doctorId) {

		Long today =
				getDoctorTodayAppointments(
						doctorId
				);

		Long completed =
				getDoctorCompletedAppointments(
						doctorId
				);

		Long total =
				getDoctorTotalAppointments(
						doctorId
				);

		Long upcoming =
				(long) appointmentRepository
						.findByDoctorIdAndAppointmentDateGreaterThanEqualOrderByAppointmentDateAscSlotAsc(
								doctorId,
								LocalDate.now()
						)
						.size();

		return new DoctorDashboardDTO(
				today,
				upcoming,
				completed,
				total
		);
	}

	public List<Appointment> getTodayAppointments(
			Long doctorId) {

		return appointmentRepository
				.findByDoctorIdAndAppointmentDateOrderBySlotAsc(
						doctorId,
						LocalDate.now()
				);
	}

	public List<Appointment> getUpcomingAppointments(
			Long doctorId) {

		return appointmentRepository
				.findByDoctorIdAndAppointmentDateGreaterThanEqualOrderByAppointmentDateAscSlotAsc(
						doctorId,
						LocalDate.now()
				);
	}

	public List<Appointment> getDoctorAppointments(
			Long doctorId) {

		return appointmentRepository
				.findByDoctorIdOrderByAppointmentDateAscSlotAsc(
						doctorId
				);
	}

	public Appointment getPatientDetails(
			Long doctorId,
			Long appointmentId) {

		return appointmentRepository
				.findByIdAndDoctorId(
						appointmentId,
						doctorId
				)
				.orElseThrow(() ->
						new RuntimeException(
								"Appointment not found"
						)
				);
	}

	public Appointment startConsultation(
			Long doctorId,
			Long appointmentId) {

		Appointment appointment =
				getPatientDetails(
						doctorId,
						appointmentId
				);

		appointment.setStatus(
				"IN_PROGRESS"
		);

		return appointmentRepository.save(
				appointment
		);
	}

	public Appointment completeConsultation(
			Long doctorId,
			Long appointmentId) {

		Appointment appointment =
				getPatientDetails(
						doctorId,
						appointmentId
				);

		appointment.setStatus(
				"COMPLETED"
		);

		return appointmentRepository.save(
				appointment
		);
	}

	public List<Appointment> getAdminTodayAppointments() {

		return appointmentRepository
				.findByConsultantTypeAndAppointmentDate(
						"ADMIN",
						LocalDate.now()
				);
	}

	public List<Appointment> getAdminUpcomingAppointments() {

		return appointmentRepository
				.findByConsultantTypeAndAppointmentDateAfter(
						"ADMIN",
						LocalDate.now()
				);
	}

	/*
	 * |--------------------------------------------------------------------------
	 * AVAILABLE SLOTS
	 * |--------------------------------------------------------------------------
	 */

    /**
     * Computes open 30-minute consultation slots between 9:00 AM and 4:00 PM IST for a doctor.
     * Excludes all active slot-blocking states ({@code BOOKED}, {@code IN_PROGRESS},
     * {@code COMPLETED}), returns empty for past dates, and filters elapsed same-day slots.
     */
	public List<String> getAvailableSlots(
			Long doctorId,
			LocalDate appointmentDate) {

		if (doctorId == null || appointmentDate == null) {
			return List.of();
		}
		// Never advertise open slots for missing, inactive, or unavailable doctors (P26R-MED-01).
		try {
			resolveValidatedDoctor(doctorId);
		} catch (IllegalArgumentException ex) {
			return List.of();
		}
		LocalDate todayIst = LocalDate.now(clock.withZone(CLINIC_ZONE));
		if (appointmentDate.isBefore(todayIst)) {
			return List.of();
		}

		List<Appointment> bookedAppointments =
				appointmentRepository
						.findByDoctorIdAndAppointmentDateAndStatusIn(
								doctorId,
								appointmentDate,
								SLOT_BLOCKING_STATUSES
						);

		List<String> bookedSlots =
				bookedAppointments.stream()
						.map(Appointment::getSlot)
						.toList();

		LocalTime nowIst = LocalTime.now(clock.withZone(CLINIC_ZONE));
		boolean isToday = appointmentDate.equals(todayIst);

		return CLINIC_SLOTS.stream()
				.filter(slot -> !bookedSlots.contains(slot))
				.filter(slot -> !isToday || LocalTime.parse(slot, SLOT_TIME_FORMATTER).isAfter(nowIst))
				.toList();
	}

}