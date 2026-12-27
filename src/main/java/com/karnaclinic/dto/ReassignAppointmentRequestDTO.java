package com.karnaclinic.dto;

import lombok.Data;

/** Admin-reviewed reassignment request specifying the target doctor and optional reason. */
@Data
public class ReassignAppointmentRequestDTO {
    private Long targetDoctorId;
    private Long expectedPreviousDoctorId;
    private String reason;
    private Boolean leaveForAdmin;
}
