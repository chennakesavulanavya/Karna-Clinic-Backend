package com.karnaclinic.controller;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.springframework.web.bind.annotation.*;

import com.karnaclinic.entity.Appointment;
import com.karnaclinic.service.AppointmentService;

import lombok.RequiredArgsConstructor;

@RestController
@RequestMapping("/api/doctor")
@RequiredArgsConstructor
@CrossOrigin(origins = {
        "http://localhost:5173",
        "https://karnaclinic.com",
        "https://www.karnaclinic.com"
})
public class DoctorAppointmentController {

    private final AppointmentService appointmentService;

    /*
    |--------------------------------------------------------------------------
    | Dashboard Statistics
    |--------------------------------------------------------------------------
    */

    @GetMapping("/dashboard/{doctorId}")
    public Map<String, Object> getDashboard(
            @PathVariable Long doctorId) {

        Map<String, Object> response =
                new HashMap<>();

        response.put(
                "todayAppointments",
                appointmentService.getDoctorTodayAppointments(
                        doctorId));

        response.put(
                "completedAppointments",
                appointmentService.getDoctorCompletedAppointments(
                        doctorId));

        response.put(
                "totalAppointments",
                appointmentService.getDoctorTotalAppointments(
                        doctorId));

        response.put(
                "upcomingAppointments",
                appointmentService.getUpcomingAppointments(
                        doctorId).size());

        return response;
    }

    /*
    |--------------------------------------------------------------------------
    | Today's Appointments
    |--------------------------------------------------------------------------
    */

    @GetMapping("/appointments/today/{doctorId}")
    public List<Appointment> getTodayAppointments(
            @PathVariable Long doctorId) {

        return appointmentService
                .getTodayAppointments(
                        doctorId);
    }

    /*
    |--------------------------------------------------------------------------
    | Upcoming Appointments
    |--------------------------------------------------------------------------
    */

    @GetMapping("/appointments/upcoming/{doctorId}")
    public List<Appointment> getUpcomingAppointments(
            @PathVariable Long doctorId) {

        return appointmentService
                .getUpcomingAppointments(
                        doctorId);
    }

    /*
    |--------------------------------------------------------------------------
    | All Doctor Appointments
    |--------------------------------------------------------------------------
    */

    @GetMapping("/appointments/{doctorId}")
    public List<Appointment> getDoctorAppointments(
            @PathVariable Long doctorId) {

        return appointmentService
                .getDoctorAppointments(
                        doctorId);
    }
    
    /*
    |--------------------------------------------------------------------------
    | Patient Details
    |--------------------------------------------------------------------------
    */

    @GetMapping("/patient/{doctorId}/{appointmentId}")
    public Appointment getPatientDetails(
            @PathVariable Long doctorId,
            @PathVariable Long appointmentId) {

        return appointmentService.getPatientDetails(
                doctorId,
                appointmentId
        );
    }

    /*
    |--------------------------------------------------------------------------
    | Start Consultation
    |--------------------------------------------------------------------------
    */

    @PutMapping("/consultation/start/{doctorId}/{appointmentId}")
    public Appointment startConsultation(
            @PathVariable Long doctorId,
            @PathVariable Long appointmentId) {

        return appointmentService.startConsultation(
                doctorId,
                appointmentId
        );
    }

    /*
    |--------------------------------------------------------------------------
    | Complete Consultation
    |--------------------------------------------------------------------------
    */

    @PutMapping("/consultation/complete/{doctorId}/{appointmentId}")
    public Appointment completeConsultation(
            @PathVariable Long doctorId,
            @PathVariable Long appointmentId) {

        return appointmentService.completeConsultation(
                doctorId,
                appointmentId
        );
    }

}