package com.karnaclinic.service;

import java.time.Clock;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.Collections;
import java.util.Locale;
import java.util.Objects;
import java.util.function.Function;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import com.karnaclinic.entity.Appointment;
import com.karnaclinic.entity.Doctor;
import com.karnaclinic.entity.MeetingStatus;
import com.karnaclinic.entity.NotificationDeliveryStatus;
import com.karnaclinic.exception.ResourceNotFoundException;
import com.karnaclinic.repository.AppointmentRepository;
import com.karnaclinic.repository.DoctorRepository;
import com.karnaclinic.service.GoogleCalendarGateway.CalendarEventCommand;
import com.karnaclinic.service.GoogleCalendarGateway.CalendarMeetingResult;
import com.karnaclinic.service.GoogleCalendarGateway.GoogleApiException;

/**
 * Orchestrates the Google Meet consultation lifecycle via the Google Calendar API.
 *
 * <p><b>Reliability guarantees (Phase 2.2B &amp; Phase 2.4C):</b></p>
 * <ul>
 *   <li><b>No DB row lock during external HTTP (GM-CR-05):</b> Acquires a short
 *       {@code PESSIMISTIC_WRITE} claim transitioning the row to {@code IN_PROGRESS} with a
 *       2-minute lease, commits immediately, and invokes Google Calendar outside the lock.
 *       Combined with a deterministic Google Calendar {@code event.id}, concurrent callers
 *       cannot create duplicate events and crashed workers recover after restart.</li>
 *   <li><b>Terminal states &amp; bounded retries (GM-CR-06, GM-CR-11):</b> Non-retryable
 *       or exhausted jobs transition to {@code FAILED_PERMANENT} or {@code CANCEL_FAILED}
 *       with {@code meetingNextAttemptAt = null}, preventing infinite polling. Cancellation
 *       resets {@code meetingAttempts = 0} so late cancellations keep a full retry budget.</li>
 *   <li><b>Shared HTTP 401 refresh &amp; link preservation (GM-CR-08):</b> Create, cancel,
 *       and reschedule all refresh and retry once on early token expiry; transient reschedule
 *       errors preserve the existing valid {@code meetingLink}.</li>
 *   <li><b>Bounded, independent channel notifications (GM-CR-04, P23-HIGH-04):</b> Email
 *       and WhatsApp each carry independent status, attempt counter, lease/next-attempt
 *       timestamp, and sanitized error code. Concurrent schedulers acquire a short
 *       {@code PESSIMISTIC_WRITE} lease per channel before calling Brevo or Meta HTTP
 *       outside the lock, apply bounded exponential backoff (1, 2, 4, 8 min capped at
 *       60 min), stop permanently after {@link #MAX_NOTIFICATION_ATTEMPTS} attempts, and
 *       never alter {@code meetingStatus = READY} on notification failure.</li>
 * </ul>
 */
@Service
public class MeetingService {

    private static final Logger log = LoggerFactory.getLogger(MeetingService.class);

    public static final int MAX_ATTEMPTS = 5;
    public static final int MAX_NOTIFICATION_ATTEMPTS = 5;
    public static final int NOTIFICATION_LEASE_MINUTES = 2;
    public static final int NOTIFICATION_BASE_BACKOFF_MINUTES = 1;
    public static final int NOTIFICATION_MAX_BACKOFF_MINUTES = 60;

    private static final int[] BACKOFF_MINUTES = { 1, 5, 15, 30, 60 };
    private static final int CLAIM_LEASE_MINUTES = 2;
    private static final int CONSULTATION_DURATION_MINUTES = 30;
    private static final ZoneId CLINIC_ZONE = ZoneId.of("Asia/Kolkata");
    private static final DateTimeFormatter SLOT_FORMATTER = DateTimeFormatter.ofPattern("h:mm a", Locale.ENGLISH);

    private enum NotificationChannel {
        EMAIL,
        WHATSAPP
    }

    private final AppointmentRepository appointmentRepository;
    private final DoctorRepository doctorRepository;
    private final GoogleOAuthService googleOAuthService;
    private final GoogleCalendarGateway calendarGateway;
    private final MeetingAccessService meetingAccessService;
    private final EmailService emailService;
    private final WhatsAppService whatsAppService;
    private final PlatformTransactionManager transactionManager;
    private final Clock clock;

    @Autowired
    public MeetingService(
            AppointmentRepository appointmentRepository,
            DoctorRepository doctorRepository,
            GoogleOAuthService googleOAuthService,
            GoogleCalendarGateway calendarGateway,
            MeetingAccessService meetingAccessService,
            EmailService emailService,
            WhatsAppService whatsAppService,
            PlatformTransactionManager transactionManager) {
        this(
                appointmentRepository,
                doctorRepository,
                googleOAuthService,
                calendarGateway,
                meetingAccessService,
                emailService,
                whatsAppService,
                transactionManager,
                Clock.systemUTC());
    }

    /** Backwards-compatible constructor for legacy unit tests not exercising reschedule locking. */
    public MeetingService(
            AppointmentRepository appointmentRepository,
            GoogleOAuthService googleOAuthService,
            GoogleCalendarGateway calendarGateway,
            MeetingAccessService meetingAccessService,
            EmailService emailService,
            WhatsAppService whatsAppService,
            PlatformTransactionManager transactionManager) {
        this(
                appointmentRepository,
                null,
                googleOAuthService,
                calendarGateway,
                meetingAccessService,
                emailService,
                whatsAppService,
                transactionManager,
                Clock.systemUTC());
    }

    /** Backwards-compatible package-private constructor for legacy tests not testing reschedule locking. */
    MeetingService(
            AppointmentRepository appointmentRepository,
            GoogleOAuthService googleOAuthService,
            GoogleCalendarGateway calendarGateway,
            MeetingAccessService meetingAccessService,
            EmailService emailService,
            WhatsAppService whatsAppService,
            PlatformTransactionManager transactionManager,
            Clock clock) {
        this(
                appointmentRepository,
                null,
                googleOAuthService,
                calendarGateway,
                meetingAccessService,
                emailService,
                whatsAppService,
                transactionManager,
                clock);
    }

    /** Full constructor allowing deterministic clock + DoctorRepository locking tests. */
    public MeetingService(
            AppointmentRepository appointmentRepository,
            DoctorRepository doctorRepository,
            GoogleOAuthService googleOAuthService,
            GoogleCalendarGateway calendarGateway,
            MeetingAccessService meetingAccessService,
            EmailService emailService,
            WhatsAppService whatsAppService,
            PlatformTransactionManager transactionManager,
            Clock clock) {
        this.appointmentRepository = appointmentRepository;
        this.doctorRepository = doctorRepository;
        this.googleOAuthService = googleOAuthService;
        this.calendarGateway = calendarGateway;
        this.meetingAccessService = meetingAccessService;
        this.emailService = emailService;
        this.whatsAppService = whatsAppService;
        this.transactionManager = transactionManager;
        this.clock = clock != null ? clock : Clock.systemUTC();
    }

    /**
     * Marks a newly paid/free confirmed appointment as ready for Google Meet creation with
     * a deterministic {@code meetingRequestId} and fresh independent notification retry state.
     */
    public void enqueueMeetingCreation(Appointment appointment) {
        if (meetingAccessService.hasJoinableMeeting(appointment) && appointment.getGoogleEventId() != null) {
            return;
        }
        appointment.setMeetingProvider(MeetingStatus.PROVIDER_GOOGLE_MEET);
        appointment.setMeetingStatus(MeetingStatus.PENDING);
        if (appointment.getMeetingRequestId() == null || appointment.getMeetingRequestId().isBlank()) {
            appointment.setMeetingRequestId("kc-meet-" + appointment.getAppointmentId());
        }
        appointment.setMeetingAttempts(0);
        appointment.setMeetingLink(null);
        appointment.setMeetingErrorCode(null);
        appointment.setMeetingNextAttemptAt(nowUtc());
        resetNotificationDeliveryState(appointment);
    }

    /**
     * Resets both independent meeting-link notification channels to a fresh retryable
     * {@code PENDING} state (used on new meeting creation and reschedules).
     */
    public void resetNotificationDeliveryState(Appointment appointment) {
        appointment.setEmailMeetingLinkSent(false);
        appointment.setEmailNotifyStatus(NotificationDeliveryStatus.PENDING);
        appointment.setEmailNotifyAttempts(0);
        appointment.setEmailNotifyNextAttemptAt(null);
        appointment.setEmailNotifyErrorCode(null);

        appointment.setWhatsappMeetingLinkSent(false);
        appointment.setWhatsappNotifyStatus(NotificationDeliveryStatus.PENDING);
        appointment.setWhatsappNotifyAttempts(0);
        appointment.setWhatsappNotifyNextAttemptAt(null);
        appointment.setWhatsappNotifyErrorCode(null);

        appointment.setMeetingLinkSent(false);
    }

    /**
     * Safely provisions a Google Meet room for {@code appointmentDbId}:
     * <ol>
     *   <li>Short ACID transaction claims the row ({@code IN_PROGRESS} lease).</li>
     *   <li>External Google Calendar API call runs <b>outside</b> any DB lock.</li>
     *   <li>Short DB save records {@code READY} (or {@code FAILED}/{@code FAILED_PERMANENT}).</li>
     *   <li>Independent, lease-protected Email and WhatsApp delivery runs only after
     *       {@code READY} is persisted.</li>
     * </ol>
     */
    public Appointment provisionMeetingForAppointment(Long appointmentDbId) {
        record ClaimResult(Appointment snapshot, boolean claimed) {}

        TransactionTemplate tx = new TransactionTemplate(transactionManager);
        ClaimResult claim = tx.execute(status -> {
            Appointment appointment = appointmentRepository.findByIdForUpdate(appointmentDbId)
                    .orElseThrow(() -> new RuntimeException("Appointment not found: " + appointmentDbId));

            // Idempotency guard: already READY with event ID -> never call Google again.
            if (meetingAccessService.hasJoinableMeeting(appointment) && appointment.getGoogleEventId() != null) {
                return new ClaimResult(appointment, false);
            }
            if (isTerminalOrCancelled(appointment)) {
                return new ClaimResult(appointment, false);
            }
            // Never trigger Google Meet generation for unpaid appointments.
            if (!isPaymentConfirmed(appointment)) {
                return new ClaimResult(appointment, false);
            }

            LocalDateTime now = nowUtc();
            // Active lease held by another thread/instance -> skip to prevent racing inserts.
            if (MeetingStatus.IN_PROGRESS.equalsIgnoreCase(appointment.getMeetingStatus())
                    && appointment.getMeetingNextAttemptAt() != null
                    && appointment.getMeetingNextAttemptAt().isAfter(now)) {
                return new ClaimResult(appointment, false);
            }

            int currentAttempts = appointment.getMeetingAttempts() == null ? 0 : appointment.getMeetingAttempts();
            if (currentAttempts >= MAX_ATTEMPTS) {
                appointment.setMeetingStatus(MeetingStatus.FAILED_PERMANENT);
                appointment.setMeetingNextAttemptAt(null);
                return new ClaimResult(appointmentRepository.save(appointment), false);
            }

            enqueueMeetingCreationIfMissing(appointment);
            appointment.setMeetingAttempts(currentAttempts + 1);
            appointment.setMeetingStatus(MeetingStatus.IN_PROGRESS);
            appointment.setMeetingNextAttemptAt(now.plusMinutes(CLAIM_LEASE_MINUTES));
            return new ClaimResult(appointmentRepository.save(appointment), true);
        });

        if (!claim.claimed()) {
            return claim.snapshot();
        }

        Appointment claimed = claim.snapshot();
        // External Google HTTP call executes strictly OUTSIDE the database row lock.
        try {
            CalendarEventCommand command = buildEventCommand(claimed);
            CalendarMeetingResult result = executeWith401Retry(
                    accessToken -> createOrUpdateEvent(accessToken, claimed, command));

            if (result == null || !meetingAccessService.isValidGoogleMeetUrl(result.meetUrl())) {
                return markMeetingFailure(claimed, "INVALID_MEET_URL", false, false);
            }

            claimed.setGoogleEventId(result.googleEventId());
            claimed.setMeetingLink(result.meetUrl().trim());
            claimed.setMeetingProvider(MeetingStatus.PROVIDER_GOOGLE_MEET);
            claimed.setMeetingStatus(MeetingStatus.READY);
            claimed.setMeetingErrorCode(null);
            claimed.setMeetingNextAttemptAt(null);
            Appointment saved = appointmentRepository.save(claimed);

            return dispatchMeetingReadyNotifications(saved);
        } catch (GoogleApiException ex) {
            boolean retryable = ex.isRetryable() && !ex.isAuthRevoked();
            return markMeetingFailure(claimed, ex.getErrorCode(), retryable, false);
        } catch (Exception ex) {
            return markMeetingFailure(claimed, "MEETING_CREATE_ERROR", true, false);
        }
    }

    /**
     * Admin-initiated idempotent retry for paid appointments whose meeting failed —
     * including {@code FAILED_PERMANENT} rows that failed before Google Calendar was
     * connected (for example {@code GOOGLE_NOT_CONNECTED}) or after token revocation.
     *
     * <p><b>Safety rules:</b> Never creates a meeting for unpaid or cancelled appointments,
     * never overwrites an existing valid {@code READY} Meet URL, and preserves the
     * deterministic {@code meetingRequestId} so Google Calendar deduplicates remote events.</p>
     */
    public Appointment retryMeetingByAdmin(Long appointmentDbId) {
        TransactionTemplate tx = new TransactionTemplate(transactionManager);
        boolean shouldProvision = Boolean.TRUE.equals(tx.execute(status -> {
            Appointment appointment = appointmentRepository.findByIdForUpdate(appointmentDbId)
                    .orElseThrow(() -> new ResourceNotFoundException("Appointment not found: " + appointmentDbId));

            if ("CANCELLED".equalsIgnoreCase(appointment.getStatus())
                    || MeetingStatus.CANCELLED.equalsIgnoreCase(appointment.getMeetingStatus())
                    || MeetingStatus.CANCEL_PENDING.equalsIgnoreCase(appointment.getMeetingStatus())
                    || MeetingStatus.CANCEL_FAILED.equalsIgnoreCase(appointment.getMeetingStatus())) {
                throw new IllegalStateException("Cancelled appointments cannot generate a meeting link.");
            }
            if (!isPaymentConfirmed(appointment)) {
                throw new IllegalStateException("Payment must be verified before generating a meeting link.");
            }
            if (meetingAccessService.hasJoinableMeeting(appointment) && appointment.getGoogleEventId() != null) {
                return false;
            }

            if (MeetingStatus.FAILED_PERMANENT.equalsIgnoreCase(appointment.getMeetingStatus())
                    || MeetingStatus.NOT_REQUIRED.equalsIgnoreCase(appointment.getMeetingStatus())) {
                appointment.setMeetingProvider(MeetingStatus.PROVIDER_GOOGLE_MEET);
                appointment.setMeetingStatus(MeetingStatus.PENDING);
                if (appointment.getMeetingRequestId() == null || appointment.getMeetingRequestId().isBlank()) {
                    appointment.setMeetingRequestId("kc-meet-" + appointment.getAppointmentId());
                }
                appointment.setMeetingAttempts(0);
                appointment.setMeetingErrorCode(null);
                appointment.setMeetingNextAttemptAt(nowUtc());
                appointmentRepository.save(appointment);
            }
            return true;
        }));

        if (!shouldProvision) {
            return appointmentRepository.findByIdForUpdate(appointmentDbId)
                    .orElseGet(() -> appointmentRepository.findById(appointmentDbId)
                            .orElseThrow(() -> new ResourceNotFoundException("Appointment not found: " + appointmentDbId)));
        }
        return provisionMeetingForAppointment(appointmentDbId);
    }

    private boolean isPaymentConfirmed(Appointment appointment) {
        String paymentStatus = appointment.getPaymentStatus();
        return "SUCCESS".equalsIgnoreCase(paymentStatus)
                || "PAID".equalsIgnoreCase(paymentStatus)
                || "NOT_REQUIRED".equalsIgnoreCase(paymentStatus);
    }

    /**
     * Marks a cancelled appointment's Google Calendar event for deletion, resets
     * {@code meetingAttempts = 0} so late cancellations receive a full retry budget
     * (GM-CR-11), and marks any unsent meeting-link notifications {@code SKIPPED}
     * so cancelled appointments are never notified on retry (P23-HIGH-04).
     */
    public void scheduleCancellation(Appointment appointment) {
        appointment.setMeetingAttempts(0);
        appointment.setMeetingErrorCode(null);
        appointment.setMeetingLink(null);
        if (!Boolean.TRUE.equals(appointment.getEmailMeetingLinkSent())) {
            appointment.setEmailNotifyStatus(NotificationDeliveryStatus.SKIPPED);
            appointment.setEmailNotifyNextAttemptAt(null);
        }
        if (!Boolean.TRUE.equals(appointment.getWhatsappMeetingLinkSent())) {
            appointment.setWhatsappNotifyStatus(NotificationDeliveryStatus.SKIPPED);
            appointment.setWhatsappNotifyNextAttemptAt(null);
        }
        if (appointment.getGoogleEventId() != null && !appointment.getGoogleEventId().isBlank()) {
            appointment.setMeetingStatus(MeetingStatus.CANCEL_PENDING);
            appointment.setMeetingNextAttemptAt(nowUtc());
        } else {
            appointment.setMeetingStatus(MeetingStatus.CANCELLED);
            appointment.setMeetingNextAttemptAt(null);
        }
    }

    /**
     * Executes idempotent Google Calendar event deletion with HTTP {@code 401} retry.
     * Exhausted or non-retryable failures transition to {@code CANCEL_FAILED} (terminal)
     * so {@code MeetingRetryScheduler} never loops infinitely (GM-CR-06).
     */
    public Appointment cancelMeetingForAppointment(Long appointmentDbId) {
        Appointment appointment = appointmentRepository.findById(appointmentDbId)
                .orElseThrow(() -> new RuntimeException("Appointment not found: " + appointmentDbId));

        if (MeetingStatus.CANCELLED.equalsIgnoreCase(appointment.getMeetingStatus())
                || MeetingStatus.CANCEL_FAILED.equalsIgnoreCase(appointment.getMeetingStatus())) {
            return appointment;
        }
        if (appointment.getGoogleEventId() == null || appointment.getGoogleEventId().isBlank()) {
            appointment.setMeetingStatus(MeetingStatus.CANCELLED);
            appointment.setMeetingLink(null);
            appointment.setMeetingNextAttemptAt(null);
            return appointmentRepository.save(appointment);
        }

        int attempts = (appointment.getMeetingAttempts() == null ? 0 : appointment.getMeetingAttempts()) + 1;
        appointment.setMeetingAttempts(attempts);
        final String eventId = appointment.getGoogleEventId();

        try {
            executeWith401Retry(accessToken -> {
                calendarGateway.deleteEvent(accessToken, eventId);
                return null;
            });
            appointment.setMeetingStatus(MeetingStatus.CANCELLED);
            appointment.setMeetingLink(null);
            appointment.setMeetingErrorCode(null);
            appointment.setMeetingNextAttemptAt(null);
            return appointmentRepository.save(appointment);
        } catch (GoogleApiException ex) {
            appointment.setMeetingErrorCode(ex.getErrorCode());
            boolean retryable = ex.isRetryable() && !ex.isAuthRevoked() && attempts < MAX_ATTEMPTS;
            if (retryable) {
                appointment.setMeetingStatus(MeetingStatus.CANCEL_PENDING);
                appointment.setMeetingNextAttemptAt(nextBackoffTime(attempts));
            } else {
                appointment.setMeetingStatus(MeetingStatus.CANCEL_FAILED);
                appointment.setMeetingNextAttemptAt(null);
            }
            return appointmentRepository.save(appointment);
        }
    }

    /**
     * Reschedules an appointment's actual {@code appointmentDate}/{@code slot} AND updates
     * the linked Google Calendar event in place (P26R-HIGH-01, GM-CR-08).
     *
     * <ol>
     *   <li>Short {@code PESSIMISTIC_WRITE} transaction validates the target date/slot
     *       against {@code Asia/Kolkata} clinic hours, locks the parent {@link Doctor} row,
     *       verifies the doctor is active/available, checks no OTHER active booking occupies
     *       the target slot, and persists the new slot + reset notification state.</li>
     *   <li>External Google Calendar update runs strictly <b>outside</b> the DB lock.</li>
     *   <li>Transient Calendar errors preserve the existing valid {@code meetingLink}.</li>
     * </ol>
     */
    public Appointment rescheduleMeeting(Long appointmentDbId, LocalDate newDate, String newSlot) {
        String normalizedSlot = AppointmentService.validateAndNormalizeSlot(newDate, newSlot, clock);

        // Read doctorId unlocked solely to establish global lock order: Doctor -> Appointment
        // (matching AppointmentService and AppointmentReassignmentService, P3513-MED-02).
        Appointment snapshot = appointmentRepository.findById(appointmentDbId)
                .orElseThrow(() -> new ResourceNotFoundException("Appointment not found: " + appointmentDbId));
        Long expectedDoctorId = snapshot.getDoctorId();

        TransactionTemplate tx = new TransactionTemplate(transactionManager);
        Appointment appointment = tx.execute(status -> {
            Doctor lockedDoctor = null;
            if (doctorRepository != null && expectedDoctorId != null) {
                lockedDoctor = doctorRepository.findByIdForUpdate(expectedDoctorId)
                        .orElseThrow(() -> new IllegalArgumentException("Selected doctor was not found."));
            }

            Appointment current = appointmentRepository.findByIdForUpdate(appointmentDbId)
                    .orElseThrow(() -> new ResourceNotFoundException("Appointment not found: " + appointmentDbId));

            // Re-verify doctor association after acquiring locks; fail with 409 conflict instead of speculative retry.
            if (!Objects.equals(expectedDoctorId, current.getDoctorId())) {
                throw new IllegalStateException(
                        "Appointment doctor assignment changed concurrently. Please refresh and retry.");
            }

            if ("CANCELLED".equalsIgnoreCase(current.getStatus())) {
                throw new IllegalStateException("Cancelled appointments cannot be rescheduled.");
            }
            if ("COMPLETED".equalsIgnoreCase(current.getStatus())) {
                throw new IllegalStateException("Completed appointments cannot be rescheduled.");
            }

            if (lockedDoctor != null) {
                if (!Boolean.TRUE.equals(lockedDoctor.getActive())) {
                    throw new IllegalArgumentException("Selected doctor account is inactive.");
                }
                if (!Boolean.TRUE.equals(lockedDoctor.getAvailable())) {
                    throw new IllegalArgumentException("Selected doctor is currently unavailable.");
                }
                if (appointmentRepository.existsActiveBookingForSlotExcludingId(
                        lockedDoctor.getId(),
                        newDate,
                        normalizedSlot,
                        AppointmentService.SLOT_BLOCKING_STATUSES,
                        current.getId())) {
                    throw new IllegalStateException("Selected time slot is already booked.");
                }
            }

            current.setAppointmentDate(newDate);
            current.setSlot(normalizedSlot);
            current.setReminderSent(false);
            resetNotificationDeliveryState(current);
            current.setMeetingAttempts(0);
            current.setMeetingErrorCode(null);

            if (current.getGoogleEventId() == null || current.getGoogleEventId().isBlank()) {
                enqueueMeetingCreation(current);
            }
            return appointmentRepository.save(current);
        });

        if (appointment.getGoogleEventId() == null || appointment.getGoogleEventId().isBlank()) {
            return provisionMeetingForAppointment(appointmentDbId);
        }

        boolean hadValidExistingLink = meetingAccessService.isValidGoogleMeetUrl(appointment.getMeetingLink());

        try {
            CalendarEventCommand command = buildEventCommand(appointment);
            CalendarMeetingResult updated = executeWith401Retry(
                    accessToken -> calendarGateway.updateMeetEvent(
                            accessToken, appointment.getGoogleEventId(), command));

            if (updated == null || !meetingAccessService.isValidGoogleMeetUrl(updated.meetUrl())) {
                return markMeetingFailure(appointment, "INVALID_MEET_URL", false, hadValidExistingLink);
            }
            appointment.setMeetingLink(updated.meetUrl().trim());
            appointment.setMeetingStatus(MeetingStatus.READY);
            appointment.setMeetingNextAttemptAt(null);
            Appointment saved = appointmentRepository.save(appointment);
            return dispatchMeetingReadyNotifications(saved);
        } catch (GoogleApiException ex) {
            boolean retryable = ex.isRetryable() && !ex.isAuthRevoked();
            return markMeetingFailure(appointment, ex.getErrorCode(), retryable, hadValidExistingLink);
        }
    }

    /**
     * Retries only due, non-terminal unsent notification channels (Brevo email or WhatsApp)
     * for an already-{@code READY} appointment without calling Google Calendar again.
     *
     * <p>Acquires a short {@code PESSIMISTIC_WRITE} lease per channel so concurrent scheduler
     * instances cannot send duplicate notifications, enforces bounded exponential backoff,
     * and transitions exhausted channels to {@code FAILED_PERMANENT} (P23-HIGH-04).</p>
     */
    public Appointment dispatchPendingNotificationsForAppointment(Long appointmentDbId) {
        if (appointmentDbId == null) {
            return null;
        }
        Appointment latest = dispatchSingleChannel(appointmentDbId, NotificationChannel.EMAIL);
        Appointment afterWhatsapp = dispatchSingleChannel(appointmentDbId, NotificationChannel.WHATSAPP);
        return afterWhatsapp != null ? afterWhatsapp : latest;
    }

    /**
     * Dispatches Email and WhatsApp Meet notifications strictly independently using
     * per-channel leases, bounded retries, and sanitized logging.
     * A failure in one channel NEVER marks the other failed, NEVER duplicates a succeeded
     * channel, and NEVER alters {@code meetingStatus = READY}.
     */
    private Appointment dispatchMeetingReadyNotifications(Appointment appointment) {
        if (appointment == null || appointment.getId() == null) {
            return appointment;
        }
        if (!meetingAccessService.hasJoinableMeeting(appointment)
                || "CANCELLED".equalsIgnoreCase(appointment.getStatus())
                || "COMPLETED".equalsIgnoreCase(appointment.getStatus())) {
            return appointment;
        }
        Appointment result = dispatchPendingNotificationsForAppointment(appointment.getId());
        return result != null ? result : appointment;
    }

    private Appointment dispatchSingleChannel(Long appointmentDbId, NotificationChannel channel) {
        record ChannelClaim(Appointment snapshot, boolean claimed, int attemptNumber) {}

        TransactionTemplate tx = new TransactionTemplate(transactionManager);
        ChannelClaim claim = tx.execute(txStatus -> {
            Appointment appointment = appointmentRepository.findByIdForUpdate(appointmentDbId).orElse(null);
            if (appointment == null) {
                return new ChannelClaim(null, false, 0);
            }

            // Never send meeting-link notifications unless a valid Google Meet link is persisted
            // and the appointment is neither cancelled nor already completed (Phase 3.2).
            if (!meetingAccessService.hasJoinableMeeting(appointment)
                    || "CANCELLED".equalsIgnoreCase(appointment.getStatus())
                    || "COMPLETED".equalsIgnoreCase(appointment.getStatus())) {
                return new ChannelClaim(appointment, false, 0);
            }

            LocalDateTime now = nowUtc();
            boolean sent = isChannelSent(appointment, channel);
            String status = normalizeNotifyStatus(getChannelStatus(appointment, channel), sent);
            int attempts = getChannelAttempts(appointment, channel);
            LocalDateTime nextAttemptAt = getChannelNextAttemptAt(appointment, channel);

            // Never repeat a succeeded delivery or retry a terminal state.
            if (sent
                    || NotificationDeliveryStatus.SENT.equals(status)
                    || NotificationDeliveryStatus.SKIPPED.equals(status)
                    || NotificationDeliveryStatus.FAILED_PERMANENT.equals(status)) {
                return new ChannelClaim(appointment, false, attempts);
            }

            // Active lease held by another thread/instance -> skip to prevent duplicate sends.
            if (NotificationDeliveryStatus.IN_PROGRESS.equals(status)
                    && nextAttemptAt != null
                    && nextAttemptAt.isAfter(now)) {
                return new ChannelClaim(appointment, false, attempts);
            }

            // Respect exponential backoff window for FAILED (and scheduled PENDING) rows.
            if (NotificationDeliveryStatus.FAILED.equals(status)
                    && (nextAttemptAt == null || nextAttemptAt.isAfter(now))) {
                return new ChannelClaim(appointment, false, attempts);
            }
            if (NotificationDeliveryStatus.PENDING.equals(status)
                    && nextAttemptAt != null
                    && nextAttemptAt.isAfter(now)) {
                return new ChannelClaim(appointment, false, attempts);
            }

            // Restart-recovery exhaustion guard: if the previous worker crashed on the final
            // allowed attempt (IN_PROGRESS with expired lease), finalize as FAILED_PERMANENT.
            if (attempts >= MAX_NOTIFICATION_ATTEMPTS) {
                setChannelState(
                        appointment,
                        channel,
                        false,
                        NotificationDeliveryStatus.FAILED_PERMANENT,
                        attempts,
                        null,
                        channelErrorCode(channel, "EXHAUSTED"));
                updateAggregateMeetingLinkSent(appointment);
                Appointment saved = appointmentRepository.save(appointment);
                log.warn(
                        "Meeting notification exhausted without resend: appointmentId={}, channel={}, status={}, attempts={}",
                        saved.getAppointmentId(),
                        channel,
                        NotificationDeliveryStatus.FAILED_PERMANENT,
                        attempts);
                return new ChannelClaim(saved, false, attempts);
            }

            int nextAttemptNumber = attempts + 1;
            setChannelState(
                    appointment,
                    channel,
                    false,
                    NotificationDeliveryStatus.IN_PROGRESS,
                    nextAttemptNumber,
                    now.plusMinutes(NOTIFICATION_LEASE_MINUTES),
                    getChannelErrorCode(appointment, channel));
            Appointment claimed = appointmentRepository.save(appointment);
            return new ChannelClaim(claimed, true, nextAttemptNumber);
        });

        if (!claim.claimed()) {
            return claim.snapshot();
        }

        Appointment snapshot = claim.snapshot();
        boolean ok = false;
        String errorCode = null;
        // External Brevo / Meta HTTP call runs strictly OUTSIDE the database row lock.
        try {
            if (!meetingAccessService.hasJoinableMeeting(snapshot)) {
                errorCode = channelErrorCode(channel, "MEETING_NOT_READY");
            } else if (channel == NotificationChannel.EMAIL) {
                ok = emailService.sendMeetingLinkReadyTracked(snapshot);
                if (!ok) {
                    errorCode = channelErrorCode(channel, "PROVIDER_REJECTED");
                }
            } else {
                ok = whatsAppService.sendMeetingLinkReadyTracked(snapshot);
                if (!ok) {
                    errorCode = channelErrorCode(channel, "PROVIDER_REJECTED");
                }
            }
        } catch (Exception ex) {
            errorCode = channelErrorCode(channel, "SEND_EXCEPTION");
            ok = false;
        }

        final boolean delivered = ok;
        final String sanitizedError = errorCode;
        final int attemptNumber = claim.attemptNumber();

        return tx.execute(txStatus -> {
            Appointment current = appointmentRepository.findByIdForUpdate(appointmentDbId).orElse(null);
            if (current == null) {
                return null;
            }
            // Do not overwrite cancellation state if the appointment was cancelled mid-send.
            if ("CANCELLED".equalsIgnoreCase(current.getStatus())
                    || !meetingAccessService.hasJoinableMeeting(current)) {
                if (!delivered && !isChannelSent(current, channel)) {
                    setChannelState(
                            current,
                            channel,
                            false,
                            NotificationDeliveryStatus.SKIPPED,
                            attemptNumber,
                            null,
                            sanitizedError);
                }
                return appointmentRepository.save(current);
            }

            if (delivered) {
                setChannelState(
                        current,
                        channel,
                        true,
                        NotificationDeliveryStatus.SENT,
                        attemptNumber,
                        null,
                        null);
                updateAggregateMeetingLinkSent(current);
                Appointment saved = appointmentRepository.save(current);
                log.info(
                        "Meeting notification delivered: appointmentId={}, channel={}, status={}, attempt={}",
                        saved.getAppointmentId(),
                        channel,
                        NotificationDeliveryStatus.SENT,
                        attemptNumber);
                return saved;
            }

            LocalDateTime now = nowUtc();
            if (attemptNumber >= MAX_NOTIFICATION_ATTEMPTS) {
                setChannelState(
                        current,
                        channel,
                        false,
                        NotificationDeliveryStatus.FAILED_PERMANENT,
                        attemptNumber,
                        null,
                        sanitizedError);
                updateAggregateMeetingLinkSent(current);
                Appointment saved = appointmentRepository.save(current);
                log.warn(
                        "Meeting notification permanently failed: appointmentId={}, channel={}, status={}, attempts={}, errorCode={}",
                        saved.getAppointmentId(),
                        channel,
                        NotificationDeliveryStatus.FAILED_PERMANENT,
                        attemptNumber,
                        sanitizedError);
                return saved;
            }

            int delayMinutes = computeNotificationBackoffMinutes(attemptNumber);
            LocalDateTime nextRetry = now.plusMinutes(delayMinutes);
            setChannelState(
                    current,
                    channel,
                    false,
                    NotificationDeliveryStatus.FAILED,
                    attemptNumber,
                    nextRetry,
                    sanitizedError);
            updateAggregateMeetingLinkSent(current);
            Appointment saved = appointmentRepository.save(current);
            log.warn(
                    "Meeting notification failed and scheduled retry: appointmentId={}, channel={}, status={}, attempt={}, backoffMinutes={}, nextAttemptAt={}, errorCode={}",
                    saved.getAppointmentId(),
                    channel,
                    NotificationDeliveryStatus.FAILED,
                    attemptNumber,
                    delayMinutes,
                    nextRetry,
                    sanitizedError);
            return saved;
        });
    }

    /**
     * Bounded exponential backoff in minutes: {@code min(60, 1 * 2^(attempt - 1))}.
     * Yields 1m, 2m, 4m, 8m, 16m, 32m, then caps strictly at 60m with no integer overflow.
     */
    static int computeNotificationBackoffMinutes(int attemptNumber) {
        int exponent = Math.min(Math.max(attemptNumber - 1, 0), 10);
        int delay = NOTIFICATION_BASE_BACKOFF_MINUTES * (1 << exponent);
        return Math.min(delay, NOTIFICATION_MAX_BACKOFF_MINUTES);
    }

    private boolean isChannelSent(Appointment a, NotificationChannel ch) {
        return ch == NotificationChannel.EMAIL
                ? Boolean.TRUE.equals(a.getEmailMeetingLinkSent())
                : Boolean.TRUE.equals(a.getWhatsappMeetingLinkSent());
    }

    private String getChannelStatus(Appointment a, NotificationChannel ch) {
        return ch == NotificationChannel.EMAIL ? a.getEmailNotifyStatus() : a.getWhatsappNotifyStatus();
    }

    private int getChannelAttempts(Appointment a, NotificationChannel ch) {
        Integer value = ch == NotificationChannel.EMAIL ? a.getEmailNotifyAttempts() : a.getWhatsappNotifyAttempts();
        return value == null ? 0 : value;
    }

    private LocalDateTime getChannelNextAttemptAt(Appointment a, NotificationChannel ch) {
        return ch == NotificationChannel.EMAIL ? a.getEmailNotifyNextAttemptAt() : a.getWhatsappNotifyNextAttemptAt();
    }

    private String getChannelErrorCode(Appointment a, NotificationChannel ch) {
        return ch == NotificationChannel.EMAIL ? a.getEmailNotifyErrorCode() : a.getWhatsappNotifyErrorCode();
    }

    private void setChannelState(
            Appointment a,
            NotificationChannel ch,
            boolean sent,
            String status,
            int attempts,
            LocalDateTime nextAttemptAt,
            String errorCode) {
        if (ch == NotificationChannel.EMAIL) {
            a.setEmailMeetingLinkSent(sent);
            a.setEmailNotifyStatus(status);
            a.setEmailNotifyAttempts(attempts);
            a.setEmailNotifyNextAttemptAt(nextAttemptAt);
            a.setEmailNotifyErrorCode(errorCode);
        } else {
            a.setWhatsappMeetingLinkSent(sent);
            a.setWhatsappNotifyStatus(status);
            a.setWhatsappNotifyAttempts(attempts);
            a.setWhatsappNotifyNextAttemptAt(nextAttemptAt);
            a.setWhatsappNotifyErrorCode(errorCode);
        }
    }

    private void updateAggregateMeetingLinkSent(Appointment appointment) {
        boolean allSent = Boolean.TRUE.equals(appointment.getEmailMeetingLinkSent())
                && Boolean.TRUE.equals(appointment.getWhatsappMeetingLinkSent());
        appointment.setMeetingLinkSent(allSent);
    }

    private String normalizeNotifyStatus(String rawStatus, boolean sentFlag) {
        if (sentFlag) {
            return NotificationDeliveryStatus.SENT;
        }
        if (rawStatus == null || rawStatus.isBlank()) {
            return NotificationDeliveryStatus.PENDING;
        }
        return rawStatus.trim().toUpperCase(Locale.ENGLISH);
    }

    private String channelErrorCode(NotificationChannel channel, String suffix) {
        return (channel == NotificationChannel.EMAIL ? "EMAIL_" : "WHATSAPP_") + suffix;
    }

    private LocalDateTime nowUtc() {
        return LocalDateTime.now(clock.withZone(ZoneOffset.UTC));
    }

    /** Runs a Google Calendar call with a single transparent token refresh retry on HTTP 401. */
    private <T> T executeWith401Retry(Function<String, T> operation) {
        String accessToken = googleOAuthService.getValidAccessToken();
        try {
            return operation.apply(accessToken);
        } catch (GoogleApiException ex) {
            if ("GOOGLE_CALENDAR_HTTP_401".equals(ex.getErrorCode())) {
                googleOAuthService.clearCachedAccessToken();
                String refreshed = googleOAuthService.getValidAccessToken();
                return operation.apply(refreshed);
            }
            throw ex;
        }
    }

    private CalendarMeetingResult createOrUpdateEvent(
            String accessToken,
            Appointment appointment,
            CalendarEventCommand command) {
        if (appointment.getGoogleEventId() != null && !appointment.getGoogleEventId().isBlank()) {
            return calendarGateway.updateMeetEvent(accessToken, appointment.getGoogleEventId(), command);
        }
        return calendarGateway.createMeetEvent(accessToken, command);
    }

    /**
     * Refreshes Google Calendar event metadata after an admin-reviewed doctor reassignment.
     * Runs strictly OUTSIDE database locks and NEVER clears an existing valid Meet link or
     * throws an exception that would roll back the reassignment (Phase 3.5.12).
     *
     * @return {@code NOT_REQUIRED}, {@code UPDATED}, or {@code FAILED}
     */
    public String refreshCalendarEventAfterReassignment(Appointment appointment) {
        if (appointment == null
                || appointment.getGoogleEventId() == null
                || appointment.getGoogleEventId().isBlank()) {
            return com.karnaclinic.entity.AppointmentReassignment.SYNC_NOT_REQUIRED;
        }
        try {
            CalendarEventCommand command = buildEventCommand(appointment);
            CalendarMeetingResult updated = executeWith401Retry(
                    accessToken -> calendarGateway.updateMeetEvent(
                            accessToken, appointment.getGoogleEventId(), command));
            if (updated != null
                    && meetingAccessService.isValidGoogleMeetUrl(updated.meetUrl())
                    && (appointment.getMeetingLink() == null || appointment.getMeetingLink().isBlank())) {
                appointment.setMeetingLink(updated.meetUrl().trim());
                appointmentRepository.save(appointment);
            }
            return com.karnaclinic.entity.AppointmentReassignment.SYNC_UPDATED;
        } catch (Exception ex) {
            log.warn(
                    "Calendar metadata refresh failed after reassignment: appointmentId={}, errorType={}",
                    appointment.getAppointmentId(),
                    ex.getClass().getSimpleName());
            return com.karnaclinic.entity.AppointmentReassignment.SYNC_FAILED;
        }
    }

    private Appointment markMeetingFailure(
            Appointment appointment,
            String errorCode,
            boolean retryable,
            boolean preserveExistingLink) {
        if (!preserveExistingLink) {
            appointment.setMeetingLink(null);
        }
        appointment.setMeetingErrorCode(errorCode);
        int attempts = appointment.getMeetingAttempts() == null ? 1 : appointment.getMeetingAttempts();
        boolean willRetry = retryable && attempts < MAX_ATTEMPTS;
        if (willRetry) {
            appointment.setMeetingStatus(MeetingStatus.FAILED);
            appointment.setMeetingNextAttemptAt(nextBackoffTime(attempts));
        } else {
            // Terminal state guarantees MeetingRetryScheduler will never retry non-retryable
            // or exhausted jobs indefinitely (GM-CR-06).
            appointment.setMeetingStatus(MeetingStatus.FAILED_PERMANENT);
            appointment.setMeetingNextAttemptAt(null);
        }
        log.warn(
                "Google Meet provisioning failed: appointmentId={}, status={}, errorCode={}, attempts={}, retryable={}",
                appointment.getAppointmentId(),
                appointment.getMeetingStatus(),
                errorCode,
                attempts,
                willRetry);
        return appointmentRepository.save(appointment);
    }

    private boolean isTerminalOrCancelled(Appointment appointment) {
        String st = appointment.getMeetingStatus();
        return MeetingStatus.CANCELLED.equalsIgnoreCase(st)
                || MeetingStatus.CANCEL_PENDING.equalsIgnoreCase(st)
                || MeetingStatus.CANCEL_FAILED.equalsIgnoreCase(st)
                || MeetingStatus.FAILED_PERMANENT.equalsIgnoreCase(st)
                || "CANCELLED".equalsIgnoreCase(appointment.getStatus());
    }

    private LocalDateTime nextBackoffTime(int attemptNumber) {
        int index = Math.min(Math.max(attemptNumber - 1, 0), BACKOFF_MINUTES.length - 1);
        return nowUtc().plusMinutes(BACKOFF_MINUTES[index]);
    }

    private void enqueueMeetingCreationIfMissing(Appointment appointment) {
        appointment.setMeetingProvider(MeetingStatus.PROVIDER_GOOGLE_MEET);
        if (appointment.getMeetingRequestId() == null || appointment.getMeetingRequestId().isBlank()) {
            appointment.setMeetingRequestId("kc-meet-" + appointment.getAppointmentId());
        }
        if (appointment.getMeetingStatus() == null || MeetingStatus.NOT_REQUIRED.equals(appointment.getMeetingStatus())) {
            appointment.setMeetingStatus(MeetingStatus.PENDING);
        }
    }

    private CalendarEventCommand buildEventCommand(Appointment appointment) {
        if (appointment.getAppointmentDate() == null || appointment.getSlot() == null || appointment.getSlot().isBlank()) {
            throw new GoogleApiException("MISSING_SLOT_DATA", "Appointment date or slot is missing.", false, false, null);
        }
        LocalTime startLocal;
        try {
            startLocal = LocalTime.parse(appointment.getSlot().trim(), SLOT_FORMATTER);
        } catch (DateTimeParseException ex) {
            // Malformed slot string is non-retryable — stop immediately instead of retrying 5x.
            throw new GoogleApiException("INVALID_SLOT_FORMAT", "Appointment slot format is invalid.", false, false, ex);
        }

        ZonedDateTime start = ZonedDateTime.of(appointment.getAppointmentDate(), startLocal, CLINIC_ZONE);
        ZonedDateTime end = start.plusMinutes(CONSULTATION_DURATION_MINUTES);

        String doctorLabel = appointment.getDoctorName() != null ? appointment.getDoctorName() : "Doctor";
        String summary = "Karna Clinic Consultation — " + appointment.getAppointmentId();
        String description = "Online video consultation with " + doctorLabel
                + " (Ref: " + appointment.getAppointmentId() + ").";

        return new CalendarEventCommand(
                summary,
                description,
                start,
                end,
                appointment.getMeetingRequestId(),
                Collections.emptyList());
    }
}
