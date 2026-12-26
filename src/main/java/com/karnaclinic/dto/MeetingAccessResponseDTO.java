package com.karnaclinic.dto;

import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * Safe response payload for authorized consultation meeting-link lookups.
 * Never exposes internal Google Calendar event IDs, request IDs, or OAuth tokens.
 */
@Data
@NoArgsConstructor
@AllArgsConstructor
public class MeetingAccessResponseDTO {

    private String appointmentId;

    private String meetingProvider;

    private String meetingStatus;

    private String meetingLink;
}
