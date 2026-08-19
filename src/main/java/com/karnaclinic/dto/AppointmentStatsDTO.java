package com.karnaclinic.dto;

public class AppointmentStatsDTO {

	private long totalAppointments;

	private long bookedAppointments;

	private long completedAppointments;

	private long cancelledAppointments;

	private long todayConsultations;

	private long completedConsultations;

	public AppointmentStatsDTO(long totalAppointments, long bookedAppointments, long completedAppointments,
			long cancelledAppointments, long todayConsultations, long completedConsultations) {

		this.totalAppointments = totalAppointments;

		this.bookedAppointments = bookedAppointments;

		this.completedAppointments = completedAppointments;

		this.cancelledAppointments = cancelledAppointments;

		this.todayConsultations = todayConsultations;

		this.completedConsultations = completedConsultations;

	}

	public long getTotalAppointments() {
		return totalAppointments;
	}

	public long getBookedAppointments() {
		return bookedAppointments;
	}

	public long getCompletedAppointments() {
		return completedAppointments;
	}

	public long getCancelledAppointments() {
		return cancelledAppointments;
	}

	public long getTodayConsultations() {
		return todayConsultations;
	}

	public long getCompletedConsultations() {
		return completedConsultations;
	}

}