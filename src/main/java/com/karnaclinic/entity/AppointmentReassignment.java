package com.karnaclinic.entity;

import java.time.LocalDateTime;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

/**
 * Durable audit record capturing admin-reviewed doctor reassignments and
 * unassignable fallbacks ({@code public.appointment_reassignments}, migration {@code V10}).
 *
 * <p>Uses {@code ON DELETE RESTRICT} foreign keys so clinical reassignment history
 * cannot be accidentally deleted alongside an appointment or doctor row.</p>
 */
@Entity
@Table(name = "appointment_reassignments")
@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class AppointmentReassignment {

    public static final String OUTCOME_REASSIGNED = "REASSIGNED";
    public static final String OUTCOME_LEFT_FOR_ADMIN = "LEFT_FOR_ADMIN";

    public static final String SYNC_NOT_REQUIRED = "NOT_REQUIRED";
    public static final String SYNC_UPDATED = "UPDATED";
    public static final String SYNC_FAILED = "FAILED";

    public static final String NOTIFY_NOT_APPLICABLE = "NOT_APPLICABLE";
    public static final String NOTIFY_PENDING = "PENDING";
    public static final String NOTIFY_SENT = "SENT";
    public static final String NOTIFY_PARTIAL_FAILURE = "PARTIAL_FAILURE";
    public static final String NOTIFY_FAILED = "FAILED";
    public static final String NOTIFY_SKIPPED = "SKIPPED";

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "appointment_id", nullable = false)
    private Long appointmentId;

    @Column(name = "previous_doctor_id")
    private Long previousDoctorId;

    @Column(name = "new_doctor_id")
    private Long newDoctorId;

    @Column(name = "previous_doctor_name", length = 255)
    private String previousDoctorName;

    @Column(name = "new_doctor_name", length = 255)
    private String newDoctorName;

    @Column(name = "admin_actor", nullable = false, length = 255)
    private String adminActor;

    @Column(name = "reason", length = 500)
    private String reason;

    @Column(name = "outcome", nullable = false, length = 64)
    private String outcome;

    @Builder.Default
    @Column(name = "calendar_sync_status", nullable = false, length = 32)
    private String calendarSyncStatus = SYNC_NOT_REQUIRED;

    @Builder.Default
    @Column(name = "patient_notify_status", nullable = false, length = 32)
    private String patientNotifyStatus = NOTIFY_PENDING;

    @Builder.Default
    @Column(name = "patient_email_notify_status", nullable = false, length = 32)
    private String patientEmailNotifyStatus = NOTIFY_NOT_APPLICABLE;

    @Builder.Default
    @Column(name = "patient_whatsapp_notify_status", nullable = false, length = 32)
    private String patientWhatsappNotifyStatus = NOTIFY_NOT_APPLICABLE;

    @Builder.Default
    @Column(name = "doctor_notify_status", nullable = false, length = 32)
    private String doctorNotifyStatus = NOTIFY_PENDING;

    @Builder.Default
    @Column(name = "doctor_email_notify_status", nullable = false, length = 32)
    private String doctorEmailNotifyStatus = NOTIFY_NOT_APPLICABLE;

    @Builder.Default
    @Column(name = "doctor_whatsapp_notify_status", nullable = false, length = 32)
    private String doctorWhatsappNotifyStatus = NOTIFY_NOT_APPLICABLE;

    @Column(name = "created_at", nullable = false)
    private LocalDateTime createdAt;
}
