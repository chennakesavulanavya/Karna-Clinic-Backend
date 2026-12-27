package com.karnaclinic.service;

import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Locale;

import org.springframework.context.annotation.Lazy;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import com.karnaclinic.entity.Appointment;
import com.karnaclinic.repository.AppointmentRepository;

import lombok.RequiredArgsConstructor;

/**
 * Scheduled background service polling today's {@code BOOKED} appointments every minute and
 * dispatching upcoming-consultation reminders via email and WhatsApp.
 *
 * <p>Architectural role: Activated by {@code @EnableScheduling} on
 * {@code KarnaClinicBackendApplication}. Explicitly uses {@code Asia/Kolkata} timezone so
 * appointment slot strings match Indian clinic hours regardless of container host UTC timezone.</p>
 *
 * <p><b>Verified discrepancies / limitations in current implementation:</b></p>
 * <ul>
 *   <li>Inline comments state reminders trigger at <b>29–30 minutes</b> before the slot,
 *       but the actual condition checks {@code minutesUntil >= 15 && minutesUntil <= 20}.</li>
 *   <li>{@link #sendReminder} marks {@code reminderSent = true} even if all four outbound
 *       email/WhatsApp calls throw exceptions (preventing retries).</li>
 *   <li>Logs patient names and appointment details to {@code System.out}.</li>
 * </ul>
 */
@Service
@Lazy(false)
@RequiredArgsConstructor
public class AppointmentReminderService {

    private final AppointmentRepository appointmentRepository;

    private final EmailService emailService;

    private final WhatsAppService whatsAppService;

    private final MeetingAccessService meetingAccessService;

    private static final ZoneId INDIA_ZONE =
            ZoneId.of("Asia/Kolkata");

    private static final DateTimeFormatter TIME_FORMATTER =
            DateTimeFormatter.ofPattern(
                    "h:mm a",
                    Locale.ENGLISH
            );

    /*
     * ============================================================
     * CHECK EVERY MINUTE
     * ============================================================
     *
     * The scheduler checks every 60 seconds.
     *
     * If an appointment is approximately 30 minutes away,
     * the reminder is sent.
     *
     */
    /**
     * Polls every 60 seconds (after a 10-second startup delay) for today's {@code BOOKED}
     * appointments (using {@code Asia/Kolkata}) whose reminder flag is still {@code false}.
     */
    @Scheduled(
            fixedRate = 60000,
            initialDelay = 10000
    )
    public void checkAppointmentReminders() {

        try {

            LocalDate today =
                    LocalDate.now(INDIA_ZONE);

            LocalDateTime now =
                    LocalDateTime.now(INDIA_ZONE);

            List<Appointment> appointments =
                    appointmentRepository
                            .findByStatusAndAppointmentDateAndReminderSent(
                                    "BOOKED",
                                    today,
                                    false
                            );

            if (appointments.isEmpty()) {

                return;
            }

            for (Appointment appointment : appointments) {

                processReminder(
                        appointment,
                        now
                );
            }

        } catch (Exception e) {

            System.err.println(
                    "Appointment reminder scheduler failed: "
                            + e.getMessage()
            );

            e.printStackTrace();
        }
    }


    /*
     * ============================================================
     * PROCESS ONE APPOINTMENT
     * ============================================================
     */
    private void processReminder(
            Appointment appointment,
            LocalDateTime now) {

        try {

            if (appointment.getAppointmentDate() == null) {

                return;
            }

            if (appointment.getSlot() == null ||
                    appointment.getSlot().isBlank()) {

                return;
            }

            if (!"BOOKED".equalsIgnoreCase(
                    appointment.getStatus())) {

                return;
            }

            LocalTime appointmentTime =
                    LocalTime.parse(
                            appointment.getSlot().trim(),
                            TIME_FORMATTER
                    );

            LocalDateTime appointmentDateTime =
                    LocalDateTime.of(
                            appointment.getAppointmentDate(),
                            appointmentTime
                    );

            long minutesUntil =
                    Duration.between(
                            now,
                            appointmentDateTime
                    ).toMinutes();

            /*
             * NOTE: Previous comment stated "29 and 30 minutes away", but the actual guard
             * triggers when the appointment is between 15 and 20 minutes away.
             *
             * Combined with reminderSent = true, this prevents repeated sending.
             */
            if (minutesUntil >= 15 &&
                    minutesUntil <= 20) {

                sendReminder(appointment);

            }

        } catch (Exception e) {

            System.err.println(
                    "Could not process reminder for appointment "
                            + appointment.getAppointmentId()
            );

            e.printStackTrace();
        }
    }


    /*
     * ============================================================
     * SEND ALL REMINDERS
     * ============================================================
     */
    /**
     * Dispatches patient and admin reminder notifications (email + WhatsApp) independently,
     * then sets {@code reminderSent = true} even if one or more deliveries fail.
     */
    private void sendReminder(
            Appointment appointment) {

        // Never send a consultation reminder containing a missing or invalid meeting link.
        // Leave reminderSent=false so once MeetingRetryScheduler repairs the Meet event,
        // the reminder can be sent safely while still inside the reminder window.
        if (!meetingAccessService.hasJoinableMeeting(appointment)) {
            System.err.println(
                    "Appointment reminder deferred: Google Meet link not READY for "
                            + appointment.getAppointmentId()
                            + " (status=" + appointment.getMeetingStatus() + ")"
            );
            return;
        }

        System.out.println(
                "===================================="
        );

        System.out.println(
                "APPOINTMENT REMINDER TRIGGERED"
        );

        System.out.println(
                "Appointment ID : "
                        + appointment.getAppointmentId()
        );

        System.out.println(
                "Patient        : "
                        + appointment.getFullName()
        );

        System.out.println(
                "Date           : "
                        + appointment.getAppointmentDate()
        );

        System.out.println(
                "Time           : "
                        + appointment.getSlot()
        );

        System.out.println(
                "===================================="
        );


        /*
         * ========================================================
         * PATIENT EMAIL
         * ========================================================
         */
        try {

            emailService.sendAppointmentReminder(
                    appointment
            );

        } catch (Exception e) {

            System.err.println(
                    "Patient reminder email failed: "
                            + e.getMessage()
            );
        }


        /*
         * ========================================================
         * ADMIN EMAIL
         * ========================================================
         */
        try {

            emailService.sendAdminAppointmentReminder(
                    appointment
            );

        } catch (Exception e) {

            System.err.println(
                    "Admin reminder email failed: "
                            + e.getMessage()
            );
        }


        /*
         * ========================================================
         * PATIENT WHATSAPP
         * ========================================================
         */
        try {

            whatsAppService.sendAppointmentReminder(
                    appointment
            );

        } catch (Exception e) {

            System.err.println(
                    "Patient reminder WhatsApp failed: "
                            + e.getMessage()
            );
        }


        /*
         * ========================================================
         * ADMIN WHATSAPP
         * ========================================================
         */
        try {

            whatsAppService.sendAdminAppointmentReminder(
                    appointment
            );

        } catch (Exception e) {

            System.err.println(
                    "Admin reminder WhatsApp failed: "
                            + e.getMessage()
            );
        }


        /*
         * ========================================================
         * MARK AS SENT
         * ========================================================
         */
        appointment.setReminderSent(true);

        appointmentRepository.save(appointment);

        System.out.println(
                "Appointment reminder completed."
        );

        System.out.println(
                "Reminder marked as sent."
        );

        System.out.println(
                "===================================="
        );
    }
}