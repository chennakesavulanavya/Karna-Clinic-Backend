package com.karnaclinic.service;

import java.util.List;

import org.springframework.stereotype.Service;

import com.karnaclinic.entity.Appointment;
import com.karnaclinic.entity.Prescription;
import com.karnaclinic.repository.AppointmentRepository;
import com.karnaclinic.repository.PrescriptionRepository;

@Service
public class PrescriptionService {

    private final PrescriptionRepository prescriptionRepository;

    private final AppointmentRepository appointmentRepository;

    private final EmailService emailService;

    private final WhatsAppService whatsAppService;

    public PrescriptionService(
            PrescriptionRepository prescriptionRepository,
            AppointmentRepository appointmentRepository,
            EmailService emailService,
            WhatsAppService whatsAppService) {

        this.prescriptionRepository = prescriptionRepository;
        this.appointmentRepository = appointmentRepository;
        this.emailService = emailService;
        this.whatsAppService = whatsAppService;
    }

    /*
     * ============================================================
     * SAVE PRESCRIPTION
     * ============================================================
     */

    public Prescription savePrescription(Prescription prescription) {

        /*
         * ========================================================
         * GET PATIENT DETAILS FROM APPOINTMENT
         * ========================================================
         *
         * The appointment already contains:
         *
         * - Full Name
         * - Age
         * - Phone
         * - Email
         *
         * So we use the appointment as the reliable source.
         */

        try {

        	Appointment appointment =
        	        appointmentRepository
        	                .findById(
        	                        Long.valueOf(prescription.getAppointmentId())
        	                )
        	                .orElseThrow(
        	                        () -> new RuntimeException(
        	                                "Appointment not found: "
        	                                        + prescription.getAppointmentId()
        	                        )
        	                );

            /*
             * Fill patient phone if it is missing
             */

            if (prescription.getPatientPhone() == null
                    || prescription.getPatientPhone().isBlank()) {

                prescription.setPatientPhone(
                        appointment.getPhone()
                );

            }

            /*
             * Fill other patient information if missing
             */

            if (prescription.getPatientName() == null
                    || prescription.getPatientName().isBlank()) {

                prescription.setPatientName(
                        appointment.getFullName()
                );

            }

            if (prescription.getPatientAge() == null) {

                prescription.setPatientAge(
                        appointment.getAge()
                );

            }

            if (prescription.getPatientEmail() == null
                    || prescription.getPatientEmail().isBlank()) {

                prescription.setPatientEmail(
                        appointment.getEmail()
                );

            }

            System.out.println(
                    "Prescription patient details loaded from appointment"
            );

            System.out.println(
                    "Patient : "
                            + prescription.getPatientName()
            );

            System.out.println(
                    "Phone   : "
                            + prescription.getPatientPhone()
            );

            System.out.println(
                    "Email   : "
                            + prescription.getPatientEmail()
            );

        } catch (Exception e) {

            System.err.println(
                    "Unable to load appointment patient details: "
                            + e.getMessage()
            );
        }

        /*
         * ========================================================
         * SAVE PRESCRIPTION
         * ========================================================
         */

        Prescription saved =
                prescriptionRepository.save(prescription);

        System.out.println(
                "Prescription saved successfully"
        );

        /*
         * ========================================================
         * SEND EMAIL
         * ========================================================
         */

        try {

            emailService.sendPrescriptionEmail(saved);

            System.out.println(
                    "Prescription Email Sent"
            );

        } catch (Exception e) {

            System.err.println(
                    "Prescription Email Failed: "
                            + e.getMessage()
            );
        }

        /*
         * ========================================================
         * SEND WHATSAPP
         * ========================================================
         */

        try {

            whatsAppService.sendPrescriptionReady(saved);

            System.out.println(
                    "Prescription WhatsApp Processed"
            );

        } catch (Exception e) {

            System.err.println(
                    "Prescription WhatsApp Failed: "
                            + e.getMessage()
            );
        }

        return saved;
    }

    /*
     * ============================================================
     * GET PRESCRIPTION
     * ============================================================
     */

    public Prescription getPrescription(String appointmentId) {

        return prescriptionRepository
                .findFirstByAppointmentIdOrderByIdDesc(appointmentId)
                .orElseThrow(
                        () -> new RuntimeException(
                                "Prescription not found"
                        )
                );
    }

    /*
     * ============================================================
     * PUBLIC SEARCH
     * ============================================================
     */

    public Prescription searchPrescription(String appointmentId) {

        return prescriptionRepository
                .findFirstByAppointmentIdOrderByIdDesc(appointmentId)
                .orElse(null);
    }

    /*
     * ============================================================
     * DOCTOR HISTORY
     * ============================================================
     */

    public List<Prescription> getDoctorPrescriptions(Long doctorId) {

        return prescriptionRepository
                .findByDoctorIdOrderByIdDesc(doctorId);
    }
}