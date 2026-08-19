package com.karnaclinic.entity;

import jakarta.persistence.*;
import java.time.LocalDateTime;

@Entity
@Table(name = "prescriptions")
public class Prescription {

	@Id
	@GeneratedValue(strategy = GenerationType.IDENTITY)
	private Long id;

	// KC-1783428773610
	@Column(name = "appointment_id")
	private String appointmentId;

	@Column(name = "doctor_id")
	private Long doctorId;

	@Column(name = "consultant_type")
	private String consultantType;

	@Column(name = "patient_name")
	private String patientName;

	@Column(name = "patient_age")
	private Integer patientAge;

	@Column(name = "patient_email")
	private String patientEmail;

	@Column(name = "patient_phone")
	private String patientPhone;

	@Column(name = "whatsapp_url")
	private String whatsappUrl;

	private String diagnosis;

	private String medicines;

	private String dosage;

	private String advice;

	@Column(name = "follow_up")
	private String followUp;

	@Column(name = "pdf_url")
	private String pdfUrl;

	@Column(name = "prescribed_at")
	private LocalDateTime prescribedAt;

	@PrePersist
	public void beforeSave() {

		prescribedAt = LocalDateTime.now();

	}

	// getters setters

	public Long getId() {
		return id;
	}

	public String getAppointmentId() {
		return appointmentId;
	}

	public void setAppointmentId(String appointmentId) {
		this.appointmentId = appointmentId;
	}

	public Long getDoctorId() {
		return doctorId;
	}

	public void setDoctorId(Long doctorId) {
		this.doctorId = doctorId;
	}

	public String getConsultantType() {
		return consultantType;
	}

	public void setConsultantType(String consultantType) {
		this.consultantType = consultantType;
	}

	public String getPatientName() {
		return patientName;
	}

	public void setPatientName(String patientName) {
		this.patientName = patientName;
	}

	public Integer getPatientAge() {
		return patientAge;
	}

	public void setPatientAge(Integer patientAge) {
		this.patientAge = patientAge;
	}

	public String getPatientEmail() {
		return patientEmail;
	}

	public void setPatientEmail(String patientEmail) {
		this.patientEmail = patientEmail;
	}

	public String getPatientPhone() {
		return patientPhone;
	}

	public void setPatientPhone(String patientPhone) {
		this.patientPhone = patientPhone;
	}

	public String getDiagnosis() {
		return diagnosis;
	}

	public void setDiagnosis(String diagnosis) {
		this.diagnosis = diagnosis;
	}

	public String getMedicines() {
		return medicines;
	}

	public void setMedicines(String medicines) {
		this.medicines = medicines;
	}

	public String getDosage() {
		return dosage;
	}

	public void setDosage(String dosage) {
		this.dosage = dosage;
	}

	public String getAdvice() {
		return advice;
	}

	public void setAdvice(String advice) {
		this.advice = advice;
	}

	public String getFollowUp() {
		return followUp;
	}

	public void setFollowUp(String followUp) {
		this.followUp = followUp;
	}

	public String getPdfUrl() {
		return pdfUrl;
	}

	public void setPdfUrl(String pdfUrl) {
		this.pdfUrl = pdfUrl;
	}

	public void setPrescribedAt(LocalDateTime prescribedAt) {

		this.prescribedAt = prescribedAt;

	}

	public String getWhatsappUrl() {

		return whatsappUrl;

	}

	public void setWhatsappUrl(String whatsappUrl) {

		this.whatsappUrl = whatsappUrl;

	}

	public LocalDateTime getPrescribedAt() {
		return prescribedAt;
	}

}