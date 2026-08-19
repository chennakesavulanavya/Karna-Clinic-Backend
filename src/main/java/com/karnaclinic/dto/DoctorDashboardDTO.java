package com.karnaclinic.dto;

import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

@Data
@NoArgsConstructor
@AllArgsConstructor
public class DoctorDashboardDTO {

    private Long todayAppointments;

    private Long upcomingAppointments;

    private Long completedAppointments;

    private Long totalAppointments;
}