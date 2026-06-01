package com.karnaclinic.dto;

import lombok.AllArgsConstructor;
import lombok.Data;

@Data
@AllArgsConstructor
public class AppointmentStatsDTO {

    private Long totalAppointments;

    private Long bookedAppointments;

    private Long completedAppointments;

    private Long cancelledAppointments;

}