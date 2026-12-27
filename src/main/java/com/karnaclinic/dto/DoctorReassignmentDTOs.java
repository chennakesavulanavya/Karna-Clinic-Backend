package com.karnaclinic.dto;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;

import lombok.Builder;
import lombok.Value;

/** Admin-only DTOs for reviewing upcoming appointments of a departing/inactive doctor. */
public final class DoctorReassignmentDTOs {

    private DoctorReassignmentDTOs() {
    }

    @Value
    @Builder
    public static class CandidateDoctorDTO {
        Long id;
        String fullName;
        String specialization;
        Boolean isAdmin;
        Boolean slotFree;
    }

    @Value
    @Builder
    public static class AppointmentReviewItemDTO {
        Long id;
        String appointmentId;
        LocalDate appointmentDate;
        String slot;
        String status;
        String consultantType;
        String specialization;
        Long currentDoctorId;
        String currentDoctorName;
        boolean eligibleForReassignment;
        String ineligibilityReason;
        List<CandidateDoctorDTO> candidateDoctors;
    }

    @Value
    @Builder
    public static class ReassignmentResultDTO {
        Long auditId;
        Long appointmentId;
        String appointmentRef;
        String outcome;
        Long previousDoctorId;
        String previousDoctorName;
        Long newDoctorId;
        String newDoctorName;
        String status;
        String calendarSyncStatus;
        String patientNotifyStatus;
        String patientEmailNotifyStatus;
        String patientWhatsappNotifyStatus;
        String doctorNotifyStatus;
        String doctorEmailNotifyStatus;
        String doctorWhatsappNotifyStatus;
        String message;
        LocalDateTime recordedAt;
    }
}
