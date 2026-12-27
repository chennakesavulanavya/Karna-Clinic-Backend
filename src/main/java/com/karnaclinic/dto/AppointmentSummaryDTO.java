package com.karnaclinic.dto;

import java.time.LocalDate;
import java.time.LocalDateTime;

import com.karnaclinic.entity.Appointment;
import com.karnaclinic.entity.MeetingStatus;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * Explicit safe response DTO for appointments.
 *
 * <p><b>Why this DTO exists instead of returning {@link Appointment} directly?</b>
 * Prevents accidental serialization of raw consultation URLs ({@code meetingLink}),
 * internal Google Calendar identifiers ({@code googleEventId}, {@code meetingRequestId}),
 * retry diagnostics ({@code meetingNextAttemptAt}, {@code meetingErrorCode}), or
 * server secrets. Callers must retrieve the actual Google Meet link exclusively through
 * {@code GET /api/appointments/{id}/meeting} after authorization verification.</p>
 */
@Data
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class AppointmentSummaryDTO {

    private Long id;
    private String appointmentId;
    private String fullName;
    private Integer age;
    private String phone;
    private String email;
    private String issue;
    private String investigations;
    private LocalDate appointmentDate;
    private String slot;
    private Boolean consent;
    private String paymentStatus;
    private Integer paymentAmount;
    private String paymentId;
    private String razorpayOrderId;
    private Long doctorId;
    private String doctorName;
    private String specialization;
    private String medicalReports;
    private String consultantType;
    private String meetingProvider;
    private String meetingStatus;
    private boolean canJoinMeeting;
    private Boolean confirmationSent;
    private Boolean meetingLinkSent;
    private String status;
    private LocalDateTime bookedAt;
    private Boolean reminderSent;
    /** Scoped capability token populated only on patient booking/verification responses. */
    private String meetingAccessToken;

    /** Maps an entity into a safe DTO with NO raw meeting URL or internal Google fields. */
    public static AppointmentSummaryDTO fromEntity(Appointment appointment) {
        return fromEntity(appointment, null);
    }

    /** Maps an entity into a safe DTO, optionally attaching a patient-scoped access token. */
    public static AppointmentSummaryDTO fromEntity(Appointment appointment, String meetingAccessToken) {
        if (appointment == null) {
            return null;
        }
        boolean ready = MeetingStatus.READY.equalsIgnoreCase(appointment.getMeetingStatus())
                && appointment.getMeetingLink() != null
                && appointment.getMeetingLink().trim().startsWith("https://meet.google.com/");
        return AppointmentSummaryDTO.builder()
                .id(appointment.getId())
                .appointmentId(appointment.getAppointmentId())
                .fullName(appointment.getFullName())
                .age(appointment.getAge())
                .phone(appointment.getPhone())
                .email(appointment.getEmail())
                .issue(appointment.getIssue())
                .investigations(appointment.getInvestigations())
                .appointmentDate(appointment.getAppointmentDate())
                .slot(appointment.getSlot())
                .consent(appointment.getConsent())
                .paymentStatus(appointment.getPaymentStatus())
                .paymentAmount(appointment.getPaymentAmount())
                .paymentId(appointment.getPaymentId())
                .razorpayOrderId(appointment.getRazorpayOrderId())
                .doctorId(appointment.getDoctorId())
                .doctorName(appointment.getDoctorName())
                .specialization(appointment.getSpecialization())
                .medicalReports(appointment.getMedicalReports())
                .consultantType(appointment.getConsultantType())
                .meetingProvider(appointment.getMeetingProvider())
                .meetingStatus(appointment.getMeetingStatus())
                .canJoinMeeting(ready)
                .confirmationSent(appointment.getConfirmationSent())
                .meetingLinkSent(appointment.getMeetingLinkSent())
                .status(appointment.getStatus())
                .bookedAt(appointment.getBookedAt())
                .reminderSent(appointment.getReminderSent())
                .meetingAccessToken(meetingAccessToken)
                .build();
    }
}
