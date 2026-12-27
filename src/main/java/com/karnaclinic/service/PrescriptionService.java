package com.karnaclinic.service;

import java.util.List;
import java.util.Optional;

import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Service;

import com.karnaclinic.entity.Appointment;
import com.karnaclinic.entity.Prescription;
import com.karnaclinic.repository.AppointmentRepository;
import com.karnaclinic.repository.PrescriptionRepository;

/**
 * Business-logic service handling prescription persistence, ownership-verified lookup,
 * doctor prescription history, and scoped patient email/WhatsApp notifications.
 *
 * <p><b>Security rules (P23-CRIT-04):</b></p>
 * <ul>
 *   <li>Every creation resolves the authoritative {@link Appointment} first, rejects
 *       missing/invalid appointments fail-closed, verifies the authenticated caller is
 *       {@code ROLE_ADMIN} or the appointment's assigned doctor, and overwrites
 *       {@code doctorId} from the authoritative appointment (never trusting client
 *       {@code doctorId}).</li>
 *   <li>Outbound patient links append a scoped, expiring {@code RX} HMAC capability token
 *       instead of relying on guessable sequential numeric IDs.</li>
 *   <li>Does not log patient names, emails, or phone numbers to stdout.</li>
 * </ul>
 */
@Service
public class PrescriptionService {

    private final PrescriptionRepository prescriptionRepository;
    private final AppointmentRepository appointmentRepository;
    private final EmailService emailService;
    private final WhatsAppService whatsAppService;
    private final MeetingAccessService meetingAccessService;
    private final PrescriptionAccessService prescriptionAccessService;

    public PrescriptionService(
            PrescriptionRepository prescriptionRepository,
            AppointmentRepository appointmentRepository,
            EmailService emailService,
            WhatsAppService whatsAppService,
            MeetingAccessService meetingAccessService,
            PrescriptionAccessService prescriptionAccessService) {
        this.prescriptionRepository = prescriptionRepository;
        this.appointmentRepository = appointmentRepository;
        this.emailService = emailService;
        this.whatsAppService = whatsAppService;
        this.meetingAccessService = meetingAccessService;
        this.prescriptionAccessService = prescriptionAccessService;
    }

    /**
     * Saves a prescription strictly after verifying caller ownership of the target
     * {@link Appointment}. Never trusts client-supplied {@code doctorId}.
     */
    public Prescription savePrescription(Prescription prescription) {
        if (prescription == null || prescription.getAppointmentId() == null
                || prescription.getAppointmentId().isBlank()) {
            throw new IllegalArgumentException("A valid appointment ID is required.");
        }

        Long numericAppointmentId;
        try {
            numericAppointmentId = Long.valueOf(prescription.getAppointmentId().trim());
        } catch (NumberFormatException ex) {
            throw new IllegalArgumentException("Invalid appointment ID format.");
        }

        Appointment appointment = appointmentRepository.findById(numericAppointmentId)
                .orElseThrow(() -> new IllegalArgumentException("Appointment not found."));

        // Enforce server-side ownership: Doctor A cannot write a prescription for Doctor B's
        // appointment, even if Doctor A spoofs doctorId in the request payload.
        if (!meetingAccessService.isAuthenticatedOwnerOrAdmin(appointment)) {
            throw new AccessDeniedException("Not authorized to create a prescription for this appointment.");
        }

        // Bind prescription strictly to authoritative appointment/doctor metadata.
        prescription.setAppointmentId(String.valueOf(appointment.getId()));
        prescription.setDoctorId(appointment.getDoctorId());

        if (prescription.getPatientPhone() == null || prescription.getPatientPhone().isBlank()) {
            prescription.setPatientPhone(appointment.getPhone());
        }
        if (prescription.getPatientName() == null || prescription.getPatientName().isBlank()) {
            prescription.setPatientName(appointment.getFullName());
        }
        if (prescription.getPatientAge() == null) {
            prescription.setPatientAge(appointment.getAge());
        }
        if (prescription.getPatientEmail() == null || prescription.getPatientEmail().isBlank()) {
            prescription.setPatientEmail(appointment.getEmail());
        }

        Prescription saved = prescriptionRepository.save(prescription);

        String patientRxToken = prescriptionAccessService
                .generatePatientPrescriptionToken(saved.getAppointmentId());

        try {
            emailService.sendPrescriptionEmail(saved, patientRxToken);
        } catch (Exception e) {
            System.err.println("Prescription email failed: " + e.getClass().getSimpleName());
        }

        try {
            whatsAppService.sendPrescriptionReady(saved, patientRxToken);
        } catch (Exception e) {
            System.err.println("Prescription WhatsApp failed: " + e.getClass().getSimpleName());
        }

        return saved;
    }

    /** Looks up the linked appointment for authorization checks without leaking existence. */
    public Optional<Appointment> findAppointmentForAuthorization(String appointmentId) {
        if (appointmentId == null || appointmentId.isBlank()) {
            return Optional.empty();
        }
        try {
            return appointmentRepository.findById(Long.valueOf(appointmentId.trim()));
        } catch (NumberFormatException ex) {
            return appointmentRepository.findByAppointmentId(appointmentId.trim());
        }
    }

    /** Fetches the latest prescription for an appointment (call ONLY after authorization). */
    public Prescription getPrescription(String appointmentId) {
        return prescriptionRepository
                .findFirstByAppointmentIdOrderByIdDesc(appointmentId)
                .orElseThrow(() -> new IllegalStateException("Prescription not found."));
    }

    /** Returns the latest prescription or {@code null} (call ONLY after authorization). */
    public Prescription searchPrescription(String appointmentId) {
        return prescriptionRepository
                .findFirstByAppointmentIdOrderByIdDesc(appointmentId)
                .orElse(null);
    }

    public List<Prescription> getDoctorPrescriptions(Long doctorId) {
        return prescriptionRepository.findByDoctorIdOrderByIdDesc(doctorId);
    }
}
