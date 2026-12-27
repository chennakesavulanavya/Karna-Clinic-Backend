package com.karnaclinic.service;

import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Lazy;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import com.karnaclinic.entity.Appointment;
import com.karnaclinic.entity.MeetingStatus;
import com.karnaclinic.repository.AppointmentRepository;

import lombok.RequiredArgsConstructor;

/**
 * Background retry worker handling:
 * <ol>
 *   <li>Due {@code PENDING}, retryable {@code FAILED}, expired {@code IN_PROGRESS} leases
 *       (restart recovery), and retryable {@code CANCEL_PENDING} jobs.</li>
 *   <li>Due, non-terminal retries of unsent Brevo email or Meta WhatsApp notifications for
 *       already-{@code READY} meetings without calling Google Calendar again (GM-CR-04,
 *       P23-HIGH-04).</li>
 * </ol>
 *
 * <p><b>Why terminal states &amp; backoff matter (GM-CR-06, P23-HIGH-04):</b>
 * {@code FAILED_PERMANENT}, {@code CANCEL_FAILED}, {@code SENT}, and {@code SKIPPED} rows
 * are excluded by repository queries, and {@link MeetingService} acquires short per-channel
 * {@code PESSIMISTIC_WRITE} leases before external HTTP calls so concurrent schedulers
 * cannot send duplicate notifications.</p>
 */
/**
 * <p>Annotated with {@link Lazy @Lazy(false)} so Spring Boot registers the {@code @Scheduled}
 * task deterministically at startup even when {@code spring.main.lazy-initialization=true}
 * is enabled (Phase 2.7.4).</p>
 */
@Service
@Lazy(false)
@RequiredArgsConstructor
public class MeetingRetryScheduler {

    private static final Logger log = LoggerFactory.getLogger(MeetingRetryScheduler.class);

    private final AppointmentRepository appointmentRepository;
    private final MeetingService meetingService;

    @Scheduled(fixedRate = 60_000, initialDelay = 15_000)
    public void processDueMeetingWork() {
        LocalDateTime now = LocalDateTime.now(ZoneOffset.UTC);

        List<Appointment> due = appointmentRepository.findDueMeetingWork(now);
        for (Appointment appointment : due) {
            try {
                int attempts = appointment.getMeetingAttempts() == null ? 0 : appointment.getMeetingAttempts();
                if (attempts >= MeetingService.MAX_ATTEMPTS) {
                    continue;
                }
                if (MeetingStatus.CANCEL_PENDING.equalsIgnoreCase(appointment.getMeetingStatus())) {
                    meetingService.cancelMeetingForAppointment(appointment.getId());
                } else {
                    meetingService.provisionMeetingForAppointment(appointment.getId());
                }
            } catch (Exception ex) {
                log.error(
                        "Meeting retry worker error: appointmentId={}, errorType={}",
                        appointment.getAppointmentId(),
                        ex.getClass().getSimpleName());
            }
        }

        // Poll strictly due, non-terminal notification channels for already-READY Meet rooms.
        List<Appointment> pendingNotifications = appointmentRepository.findReadyWithUnsentNotifications(now);
        for (Appointment appointment : pendingNotifications) {
            try {
                meetingService.dispatchPendingNotificationsForAppointment(appointment.getId());
            } catch (Exception ex) {
                log.error(
                        "Meeting notification retry error: appointmentId={}, errorType={}",
                        appointment.getAppointmentId(),
                        ex.getClass().getSimpleName());
            }
        }
    }
}
