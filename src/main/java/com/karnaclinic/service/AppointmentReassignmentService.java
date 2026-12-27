package com.karnaclinic.service;

import java.time.Clock;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Objects;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import com.karnaclinic.dto.DoctorReassignmentDTOs.AppointmentReviewItemDTO;
import com.karnaclinic.dto.DoctorReassignmentDTOs.CandidateDoctorDTO;
import com.karnaclinic.dto.DoctorReassignmentDTOs.ReassignmentResultDTO;
import com.karnaclinic.dto.ReassignAppointmentRequestDTO;
import com.karnaclinic.entity.Appointment;
import com.karnaclinic.entity.AppointmentReassignment;
import com.karnaclinic.entity.Doctor;
import com.karnaclinic.exception.ResourceNotFoundException;
import com.karnaclinic.repository.AppointmentReassignmentRepository;
import com.karnaclinic.repository.AppointmentRepository;
import com.karnaclinic.repository.DoctorRepository;

/**
 * Admin-reviewed appointment reassignment service supporting safe doctor departure
 * workflows without deleting clinical records or silently cancelling appointments
 * (Phase 3.5.12, Decisions B & C).
 *
 * <p><b>Safety rules:</b></p>
 * <ul>
 *   <li>Only future/non-elapsed {@code BOOKED} appointments in {@code Asia/Kolkata} are
 *       eligible for reassignment. {@code PENDING_PAYMENT}, {@code IN_PROGRESS},
 *       {@code COMPLETED}, {@code CANCELLED}, and past/elapsed {@code BOOKED} rows are
 *       preserved without reassignment.</li>
 *   <li>No automated specialty matching from free-text {@code consultantType} or
 *       {@code specialization}: administrators explicitly review and confirm target doctors.</li>
 *   <li>Locks target {@code Doctor} before {@code Appointment} (consistent with booking and
 *       rescheduling lock ordering to prevent deadlocks) and relies on {@code V5}'s
 *       {@code ux_appointments_doctor_date_slot_active} index as defense in depth.</li>
 *   <li>External Google Calendar, email, and WhatsApp calls run strictly OUTSIDE the DB
 *       transaction; external failures never undo a valid database reassignment.</li>
 * </ul>
 */
@Service
public class AppointmentReassignmentService {

    private static final Logger log = LoggerFactory.getLogger(AppointmentReassignmentService.class);
    private static final ZoneId CLINIC_ZONE = ZoneId.of("Asia/Kolkata");
    private static final DateTimeFormatter SLOT_FORMATTER =
            DateTimeFormatter.ofPattern("h:mm a", Locale.ENGLISH);

    private final AppointmentRepository appointmentRepository;
    private final DoctorRepository doctorRepository;
    private final AppointmentReassignmentRepository reassignmentRepository;
    private final MeetingService meetingService;
    private final EmailService emailService;
    private final WhatsAppService whatsAppService;
    private final PlatformTransactionManager transactionManager;
    private final Clock clock;

    @Autowired
    public AppointmentReassignmentService(
            AppointmentRepository appointmentRepository,
            DoctorRepository doctorRepository,
            AppointmentReassignmentRepository reassignmentRepository,
            MeetingService meetingService,
            EmailService emailService,
            WhatsAppService whatsAppService,
            PlatformTransactionManager transactionManager) {
        this(
                appointmentRepository,
                doctorRepository,
                reassignmentRepository,
                meetingService,
                emailService,
                whatsAppService,
                transactionManager,
                Clock.systemUTC());
    }

    /** Package-private constructor allowing deterministic clock control in unit tests. */
    AppointmentReassignmentService(
            AppointmentRepository appointmentRepository,
            DoctorRepository doctorRepository,
            AppointmentReassignmentRepository reassignmentRepository,
            MeetingService meetingService,
            EmailService emailService,
            WhatsAppService whatsAppService,
            PlatformTransactionManager transactionManager,
            Clock clock) {
        this.appointmentRepository = appointmentRepository;
        this.doctorRepository = doctorRepository;
        this.reassignmentRepository = reassignmentRepository;
        this.meetingService = meetingService;
        this.emailService = emailService;
        this.whatsAppService = whatsAppService;
        this.transactionManager = transactionManager;
        this.clock = clock != null ? clock : Clock.systemUTC();
    }

    /** Lists a doctor's appointments from today (IST) onward with eligibility & candidate review data. */
    public List<AppointmentReviewItemDTO> listAppointmentsForDoctorDeparture(Long doctorId) {
        doctorRepository.findById(doctorId)
                .orElseThrow(() -> new ResourceNotFoundException("Doctor not found."));
        LocalDate todayIst = LocalDate.now(clock.withZone(CLINIC_ZONE));
        LocalTime nowIst = LocalTime.now(clock.withZone(CLINIC_ZONE));

        List<Appointment> upcoming = appointmentRepository
                .findByDoctorIdAndAppointmentDateGreaterThanEqualOrderByAppointmentDateAscSlotAsc(doctorId, todayIst);
        List<Doctor> activeAvailableDoctors = doctorRepository
                .findByActiveTrueAndAvailableTrueOrderByDisplayOrderAsc();

        List<AppointmentReviewItemDTO> items = new ArrayList<>();
        for (Appointment appt : upcoming) {
            String ineligibility = evaluateIneligibilityReason(appt, todayIst, nowIst);
            boolean eligible = ineligibility == null;
            List<CandidateDoctorDTO> candidates = new ArrayList<>();
            if (eligible) {
                for (Doctor candidate : activeAvailableDoctors) {
                    if (candidate.getId().equals(doctorId)) {
                        continue;
                    }
                    boolean slotFree = !appointmentRepository.existsActiveBookingForSlotExcludingId(
                            candidate.getId(),
                            appt.getAppointmentDate(),
                            appt.getSlot(),
                            AppointmentService.SLOT_BLOCKING_STATUSES,
                            appt.getId());
                    candidates.add(CandidateDoctorDTO.builder()
                            .id(candidate.getId())
                            .fullName(candidate.getFullName())
                            .specialization(candidate.getSpecialization())
                            .isAdmin(Boolean.TRUE.equals(candidate.getIsAdmin()))
                            .slotFree(slotFree)
                            .build());
                }
            }
            items.add(AppointmentReviewItemDTO.builder()
                    .id(appt.getId())
                    .appointmentId(appt.getAppointmentId())
                    .appointmentDate(appt.getAppointmentDate())
                    .slot(appt.getSlot())
                    .status(appt.getStatus())
                    .consultantType(appt.getConsultantType())
                    .specialization(appt.getSpecialization())
                    .currentDoctorId(appt.getDoctorId())
                    .currentDoctorName(appt.getDoctorName())
                    .eligibleForReassignment(eligible)
                    .ineligibilityReason(ineligibility)
                    .candidateDoctors(candidates)
                    .build());
        }
        return items;
    }

    /** Lists all upcoming eligible {@code BOOKED} appointments still assigned to inactive doctors. */
    public List<AppointmentReviewItemDTO> listPendingReassignmentsForInactiveDoctors() {
        List<AppointmentReviewItemDTO> result = new ArrayList<>();
        for (Doctor doctor : doctorRepository.findAllByOrderByDisplayOrderAsc()) {
            if (!Boolean.TRUE.equals(doctor.getActive())) {
                for (AppointmentReviewItemDTO item : listAppointmentsForDoctorDeparture(doctor.getId())) {
                    if (item.isEligibleForReassignment()) {
                        result.add(item);
                    }
                }
            }
        }
        return result;
    }

    /** Returns the durable reassignment audit trail for a single appointment. */
    public List<AppointmentReassignment> getAuditHistory(Long appointmentDbId) {
        return reassignmentRepository.findByAppointmentIdOrderByCreatedAtDesc(appointmentDbId);
    }

    /**
     * Executes an admin-reviewed appointment reassignment (or records an explicit
     * {@code LEFT_FOR_ADMIN} fallback) with consistent row locking and non-blocking
     * external Calendar/email/WhatsApp updates.
     */
    public ReassignmentResultDTO reassignAppointment(
            Long appointmentDbId,
            ReassignAppointmentRequestDTO request,
            String adminActor) {
        if (request == null) {
            throw new IllegalArgumentException("Reassignment request payload is required.");
        }
        String safeActor = (adminActor != null && !adminActor.isBlank()) ? adminActor.trim() : "admin";
        String safeReason = sanitizeReason(request.getReason());
        boolean leaveForAdmin = Boolean.TRUE.equals(request.getLeaveForAdmin());

        if (!leaveForAdmin && request.getTargetDoctorId() == null) {
            throw new IllegalArgumentException(
                    "Select an active, available target doctor or explicitly choose leaveForAdmin.");
        }

        record CommittedOutcome(
                Appointment appointment,
                AppointmentReassignment audit,
                Long previousDoctorId,
                String previousDoctorName,
                Doctor targetDoctor) {}

        TransactionTemplate tx = new TransactionTemplate(transactionManager);
        CommittedOutcome committed = tx.execute(txStatus -> {
            LocalDate todayIst = LocalDate.now(clock.withZone(CLINIC_ZONE));
            LocalTime nowIst = LocalTime.now(clock.withZone(CLINIC_ZONE));

            // Lock target Doctor FIRST (consistent with booking/reschedule lock order) to prevent deadlocks.
            Doctor targetDoctor = null;
            if (!leaveForAdmin) {
                targetDoctor = doctorRepository.findByIdForUpdate(request.getTargetDoctorId())
                        .orElseThrow(() -> new ResourceNotFoundException("Selected target doctor was not found."));
                if (!Boolean.TRUE.equals(targetDoctor.getActive())) {
                    throw new IllegalStateException("Selected target doctor account is inactive.");
                }
                if (!Boolean.TRUE.equals(targetDoctor.getAvailable())) {
                    throw new IllegalStateException("Selected target doctor is currently unavailable.");
                }
            }

            Appointment current = appointmentRepository.findByIdForUpdate(appointmentDbId)
                    .orElseThrow(() -> new ResourceNotFoundException("Appointment not found."));

            String ineligibility = evaluateIneligibilityReason(current, todayIst, nowIst);
            if (ineligibility != null) {
                throw new IllegalStateException(ineligibility);
            }

            Long previousDoctorId = current.getDoctorId();
            String previousDoctorName = current.getDoctorName();

            // Optimistic concurrency check against stale reassignment reviews (P3513-LOW-01).
            if (request.getExpectedPreviousDoctorId() != null
                    && !Objects.equals(request.getExpectedPreviousDoctorId(), previousDoctorId)) {
                throw new IllegalStateException(
                        "Appointment doctor assignment changed concurrently. Please refresh and retry.");
            }

            if (leaveForAdmin) {
                // Leave appointment completely intact for admin handling; record durable audit entry.
                AppointmentReassignment audit = reassignmentRepository.save(AppointmentReassignment.builder()
                        .appointmentId(current.getId())
                        .previousDoctorId(previousDoctorId)
                        .previousDoctorName(previousDoctorName)
                        .newDoctorId(null)
                        .newDoctorName(null)
                        .adminActor(safeActor)
                        .reason(safeReason)
                        .outcome(AppointmentReassignment.OUTCOME_LEFT_FOR_ADMIN)
                        .calendarSyncStatus(AppointmentReassignment.SYNC_NOT_REQUIRED)
                        .patientNotifyStatus(AppointmentReassignment.NOTIFY_SKIPPED)
                        .patientEmailNotifyStatus(AppointmentReassignment.NOTIFY_SKIPPED)
                        .patientWhatsappNotifyStatus(AppointmentReassignment.NOTIFY_SKIPPED)
                        .doctorNotifyStatus(AppointmentReassignment.NOTIFY_SKIPPED)
                        .doctorEmailNotifyStatus(AppointmentReassignment.NOTIFY_SKIPPED)
                        .doctorWhatsappNotifyStatus(AppointmentReassignment.NOTIFY_SKIPPED)
                        .createdAt(nowUtc())
                        .build());
                return new CommittedOutcome(current, audit, previousDoctorId, previousDoctorName, null);
            }

            if (targetDoctor.getId().equals(previousDoctorId)) {
                throw new IllegalStateException("Appointment is already assigned to the selected doctor.");
            }
            if (appointmentRepository.existsActiveBookingForSlotExcludingId(
                    targetDoctor.getId(),
                    current.getAppointmentDate(),
                    current.getSlot(),
                    AppointmentService.SLOT_BLOCKING_STATUSES,
                    current.getId())) {
                throw new IllegalStateException("Selected target doctor already has a booking in that time slot.");
            }

            // Preserve appointment status, payment fields, meeting link, and consultation history.
            current.setDoctorId(targetDoctor.getId());
            current.setDoctorName(targetDoctor.getFullName());
            current.setSpecialization(targetDoctor.getSpecialization());
            Appointment saved = appointmentRepository.save(current);

            AppointmentReassignment audit = reassignmentRepository.save(AppointmentReassignment.builder()
                    .appointmentId(saved.getId())
                    .previousDoctorId(previousDoctorId)
                    .previousDoctorName(previousDoctorName)
                    .newDoctorId(targetDoctor.getId())
                    .newDoctorName(targetDoctor.getFullName())
                    .adminActor(safeActor)
                    .reason(safeReason)
                    .outcome(AppointmentReassignment.OUTCOME_REASSIGNED)
                    .calendarSyncStatus(
                            saved.getGoogleEventId() != null && !saved.getGoogleEventId().isBlank()
                                    ? AppointmentReassignment.SYNC_FAILED
                                    : AppointmentReassignment.SYNC_NOT_REQUIRED)
                    .patientNotifyStatus(AppointmentReassignment.NOTIFY_PENDING)
                    .patientEmailNotifyStatus(AppointmentReassignment.NOTIFY_PENDING)
                    .patientWhatsappNotifyStatus(AppointmentReassignment.NOTIFY_PENDING)
                    .doctorNotifyStatus(AppointmentReassignment.NOTIFY_PENDING)
                    .doctorEmailNotifyStatus(AppointmentReassignment.NOTIFY_PENDING)
                    .doctorWhatsappNotifyStatus(AppointmentReassignment.NOTIFY_PENDING)
                    .createdAt(nowUtc())
                    .build());

            return new CommittedOutcome(saved, audit, previousDoctorId, previousDoctorName, targetDoctor);
        });

        if (leaveForAdmin) {
            return toResultDto(committed.audit(), committed.appointment(), committed.previousDoctorName(), null,
                    "Appointment left intact for admin handling.");
        }

        // External integrations run strictly OUTSIDE DB locks; failures never roll back reassignment.
        String calendarStatus = safeRefreshCalendar(committed.appointment());
        ChannelOutcome patientOutcome = safeNotifyPatient(committed.appointment(), committed.previousDoctorName());
        ChannelOutcome doctorOutcome = safeNotifyDoctor(committed.appointment(), committed.targetDoctor());

        AppointmentReassignment updatedAudit = tx.execute(txStatus -> {
            AppointmentReassignment audit = reassignmentRepository
                    .findById(committed.audit().getId())
                    .orElse(committed.audit());
            audit.setCalendarSyncStatus(calendarStatus);
            audit.setPatientEmailNotifyStatus(patientOutcome.emailStatus());
            audit.setPatientWhatsappNotifyStatus(patientOutcome.whatsappStatus());
            audit.setPatientNotifyStatus(patientOutcome.aggregateStatus());
            audit.setDoctorEmailNotifyStatus(doctorOutcome.emailStatus());
            audit.setDoctorWhatsappNotifyStatus(doctorOutcome.whatsappStatus());
            audit.setDoctorNotifyStatus(doctorOutcome.aggregateStatus());
            return reassignmentRepository.save(audit);
        });

        log.info(
                "Appointment reassigned: appointmentId={}, previousDoctorId={}, newDoctorId={}, calendar={}, patientNotify={} (email={}, wa={}), doctorNotify={} (email={}, wa={})",
                committed.appointment().getAppointmentId(),
                committed.previousDoctorId(),
                committed.targetDoctor().getId(),
                calendarStatus,
                patientOutcome.aggregateStatus(),
                patientOutcome.emailStatus(),
                patientOutcome.whatsappStatus(),
                doctorOutcome.aggregateStatus(),
                doctorOutcome.emailStatus(),
                doctorOutcome.whatsappStatus());

        return toResultDto(
                updatedAudit,
                committed.appointment(),
                committed.previousDoctorName(),
                committed.targetDoctor().getFullName(),
                "Appointment reassigned successfully.");
    }

    /** Returns {@code null} iff appointment is a future/non-elapsed {@code BOOKED} appointment in IST. */
    public String evaluateIneligibilityReason(Appointment appointment, LocalDate todayIst, LocalTime nowIst) {
        if (appointment == null) {
            return "Appointment not found.";
        }
        String status = appointment.getStatus() != null
                ? appointment.getStatus().trim().toUpperCase(Locale.ENGLISH)
                : "";
        if (!"BOOKED".equals(status)) {
            return "Only BOOKED appointments can be reassigned (current status: " + (status.isEmpty() ? "UNKNOWN" : status) + ").";
        }
        LocalDate date = appointment.getAppointmentDate();
        if (date == null) {
            return "Appointment date is missing.";
        }
        if (date.isBefore(todayIst)) {
            return "Past appointments cannot be reassigned.";
        }
        if (date.equals(todayIst)) {
            if (appointment.getSlot() == null || appointment.getSlot().isBlank()) {
                return "Appointment slot is missing.";
            }
            try {
                LocalTime slotTime = LocalTime.parse(appointment.getSlot().trim(), SLOT_FORMATTER);
                if (!slotTime.isAfter(nowIst)) {
                    return "Elapsed same-day appointments cannot be reassigned.";
                }
            } catch (DateTimeParseException ex) {
                return "Appointment slot format is invalid.";
            }
        }
        return null;
    }

    private String safeRefreshCalendar(Appointment appointment) {
        try {
            return meetingService.refreshCalendarEventAfterReassignment(appointment);
        } catch (Exception ex) {
            log.warn("Reassignment calendar sync error: appointmentId={}, errorType={}",
                    appointment.getAppointmentId(), ex.getClass().getSimpleName());
            return AppointmentReassignment.SYNC_FAILED;
        }
    }

    /** Per-channel notification outcomes paired with the derived aggregate status (V12). */
    public record ChannelOutcome(String emailStatus, String whatsappStatus, String aggregateStatus) {}

    /**
     * Derives the aggregate notification status strictly from the two per-channel outcomes:
     * <ul>
     *   <li>Both {@code NOT_APPLICABLE}/{@code SKIPPED} -&gt; {@code SKIPPED}</li>
     *   <li>All attempted channels {@code SENT} (zero {@code FAILED}) -&gt; {@code SENT}</li>
     *   <li>Mixed {@code SENT} and {@code FAILED} -&gt; {@code PARTIAL_FAILURE}</li>
     *   <li>All attempted channels {@code FAILED} (zero {@code SENT}) -&gt; {@code FAILED}</li>
     * </ul>
     */
    public static String deriveAggregateNotifyStatus(String emailStatus, String whatsappStatus) {
        boolean emailSent = AppointmentReassignment.NOTIFY_SENT.equals(emailStatus);
        boolean emailFailed = AppointmentReassignment.NOTIFY_FAILED.equals(emailStatus);
        boolean waSent = AppointmentReassignment.NOTIFY_SENT.equals(whatsappStatus);
        boolean waFailed = AppointmentReassignment.NOTIFY_FAILED.equals(whatsappStatus);

        int sentCount = (emailSent ? 1 : 0) + (waSent ? 1 : 0);
        int failedCount = (emailFailed ? 1 : 0) + (waFailed ? 1 : 0);

        if (sentCount == 0 && failedCount == 0) {
            return AppointmentReassignment.NOTIFY_SKIPPED;
        }
        if (sentCount > 0 && failedCount > 0) {
            return AppointmentReassignment.NOTIFY_PARTIAL_FAILURE;
        }
        if (sentCount > 0) {
            return AppointmentReassignment.NOTIFY_SENT;
        }
        return AppointmentReassignment.NOTIFY_FAILED;
    }

    private ChannelOutcome safeNotifyPatient(Appointment appointment, String previousDoctorName) {
        String emailStatus = AppointmentReassignment.NOTIFY_NOT_APPLICABLE;
        if (appointment.getEmail() != null && !appointment.getEmail().isBlank()) {
            try {
                emailStatus = emailService.sendAppointmentReassignedPatient(appointment, previousDoctorName)
                        ? AppointmentReassignment.NOTIFY_SENT
                        : AppointmentReassignment.NOTIFY_FAILED;
            } catch (Exception ex) {
                log.warn("Reassignment patient email failed: appointmentId={}, errorType={}",
                        appointment.getAppointmentId(), ex.getClass().getSimpleName());
                emailStatus = AppointmentReassignment.NOTIFY_FAILED;
            }
        }
        String waStatus = AppointmentReassignment.NOTIFY_NOT_APPLICABLE;
        if (appointment.getPhone() != null && !appointment.getPhone().isBlank()) {
            try {
                waStatus = whatsAppService.sendAppointmentReassignedPatient(appointment, previousDoctorName)
                        ? AppointmentReassignment.NOTIFY_SENT
                        : AppointmentReassignment.NOTIFY_FAILED;
            } catch (Exception ex) {
                log.warn("Reassignment patient WhatsApp failed: appointmentId={}, errorType={}",
                        appointment.getAppointmentId(), ex.getClass().getSimpleName());
                waStatus = AppointmentReassignment.NOTIFY_FAILED;
            }
        }
        return new ChannelOutcome(emailStatus, waStatus, deriveAggregateNotifyStatus(emailStatus, waStatus));
    }

    private ChannelOutcome safeNotifyDoctor(Appointment appointment, Doctor targetDoctor) {
        String emailStatus = AppointmentReassignment.NOTIFY_NOT_APPLICABLE;
        if (targetDoctor.getEmail() != null && !targetDoctor.getEmail().isBlank()) {
            try {
                emailStatus = emailService.sendAppointmentReassignedDoctor(appointment, targetDoctor)
                        ? AppointmentReassignment.NOTIFY_SENT
                        : AppointmentReassignment.NOTIFY_FAILED;
            } catch (Exception ex) {
                log.warn("Reassignment doctor email failed: appointmentId={}, errorType={}",
                        appointment.getAppointmentId(), ex.getClass().getSimpleName());
                emailStatus = AppointmentReassignment.NOTIFY_FAILED;
            }
        }
        String waStatus = AppointmentReassignment.NOTIFY_NOT_APPLICABLE;
        if (targetDoctor.getPhone() != null && !targetDoctor.getPhone().isBlank()) {
            try {
                waStatus = whatsAppService.sendAppointmentReassignedDoctor(appointment, targetDoctor)
                        ? AppointmentReassignment.NOTIFY_SENT
                        : AppointmentReassignment.NOTIFY_FAILED;
            } catch (Exception ex) {
                log.warn("Reassignment doctor WhatsApp failed: appointmentId={}, errorType={}",
                        appointment.getAppointmentId(), ex.getClass().getSimpleName());
                waStatus = AppointmentReassignment.NOTIFY_FAILED;
            }
        }
        return new ChannelOutcome(emailStatus, waStatus, deriveAggregateNotifyStatus(emailStatus, waStatus));
    }

    private String sanitizeReason(String reason) {
        if (reason == null || reason.isBlank()) {
            return null;
        }
        String trimmed = reason.trim();
        return trimmed.length() > 500 ? trimmed.substring(0, 500) : trimmed;
    }

    private LocalDateTime nowUtc() {
        return LocalDateTime.now(clock.withZone(ZoneOffset.UTC));
    }

    private ReassignmentResultDTO toResultDto(
            AppointmentReassignment audit,
            Appointment appointment,
            String previousDoctorName,
            String newDoctorName,
            String message) {
        return ReassignmentResultDTO.builder()
                .auditId(audit.getId())
                .appointmentId(appointment.getId())
                .appointmentRef(appointment.getAppointmentId())
                .outcome(audit.getOutcome())
                .previousDoctorId(audit.getPreviousDoctorId())
                .previousDoctorName(previousDoctorName)
                .newDoctorId(audit.getNewDoctorId())
                .newDoctorName(newDoctorName)
                .status(appointment.getStatus())
                .calendarSyncStatus(audit.getCalendarSyncStatus())
                .patientNotifyStatus(audit.getPatientNotifyStatus())
                .patientEmailNotifyStatus(audit.getPatientEmailNotifyStatus())
                .patientWhatsappNotifyStatus(audit.getPatientWhatsappNotifyStatus())
                .doctorNotifyStatus(audit.getDoctorNotifyStatus())
                .doctorEmailNotifyStatus(audit.getDoctorEmailNotifyStatus())
                .doctorWhatsappNotifyStatus(audit.getDoctorWhatsappNotifyStatus())
                .message(message)
                .recordedAt(audit.getCreatedAt())
                .build();
    }
}
