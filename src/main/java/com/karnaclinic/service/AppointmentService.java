package com.karnaclinic.service;

import java.util.List;

import org.springframework.stereotype.Service;

import com.karnaclinic.dto.AppointmentStatsDTO;
import com.karnaclinic.entity.Appointment;
import com.karnaclinic.repository.AppointmentRepository;

import lombok.RequiredArgsConstructor;

@Service
@RequiredArgsConstructor
public class AppointmentService {

    private final AppointmentRepository appointmentRepository;

    private final EmailService emailService;

    /**
     * Save Appointment
     */
    public Appointment saveAppointment(
            Appointment appointment) {

        Appointment savedAppointment =
                appointmentRepository.save(
                        appointment
                );

        try {

            emailService.sendAppointmentConfirmation(
                    savedAppointment
            );
            
            emailService.sendAdminNotification(savedAppointment);


        } catch (Exception e) {

            System.out.println(
                    "Email sending failed: "
            );
            
            e.printStackTrace();
        }

        return savedAppointment;
    }

    /**
     * Dashboard Statistics
     */
    public AppointmentStatsDTO getDashboardStats() {

        Long total =
                appointmentRepository
                        .getTotalAppointments();

        Long booked =
                appointmentRepository
                        .countByStatus("BOOKED");

        Long completed =
                appointmentRepository
                        .countByStatus("COMPLETED");

        Long cancelled =
                appointmentRepository
                        .countByStatus("CANCELLED");

        return new AppointmentStatsDTO(
                total,
                booked,
                completed,
                cancelled
        );
    }

    /**
     * Recent Appointments
     */
    public List<Appointment> getRecentAppointments() {

        return appointmentRepository
                .findTop5ByOrderByBookedAtDesc();
    }

    /**
     * All Appointments
     */
    public List<Appointment> getAllAppointments() {

        return appointmentRepository
                .findAllByOrderByBookedAtDesc();
    }

    /**
     * Get Appointment By ID
     */
    public Appointment getAppointmentById(
            Long id) {

        return appointmentRepository
                .findById(id)
                .orElseThrow(() ->
                        new RuntimeException(
                                "Appointment not found with ID: " + id
                        )
                );
    }

    /**
     * Update Appointment Status
     */
    public Appointment updateAppointmentStatus(
            Long id,
            String status) {

        Appointment appointment =
                appointmentRepository
                        .findById(id)
                        .orElseThrow(() ->
                                new RuntimeException(
                                        "Appointment not found with ID: " + id
                                )
                        );

        appointment.setStatus(status);

        return appointmentRepository.save(
                appointment
        );
    }
    

    /**
     * Delete Appointment
     */
    public void deleteAppointment(
            Long id) {

        Appointment appointment =
                appointmentRepository
                        .findById(id)
                        .orElseThrow(() ->
                                new RuntimeException(
                                        "Appointment not found with ID: " + id
                                )
                        );

        appointmentRepository.delete(
                appointment
        );
    }
}