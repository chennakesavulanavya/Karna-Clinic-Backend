package com.karnaclinic.service;

import org.springframework.stereotype.Service;

@Service
public class MeetingService {

	private static final String JITSI_BASE_URL = "https://meet.jit.si/";

	/**
	 * Generates a unique Jitsi Meeting Link
	 */
	public String generateMeetingLink(String appointmentId) {

		return JITSI_BASE_URL + "KarnaClinic-" + appointmentId;

	}

}