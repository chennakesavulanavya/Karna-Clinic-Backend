package com.karnaclinic.dto;

import java.time.LocalDate;

import lombok.Data;

/** Request payload for rescheduling an appointment and its linked Google Calendar event. */
@Data
public class RescheduleRequestDTO {

    private LocalDate appointmentDate;

    private String slot;
}
