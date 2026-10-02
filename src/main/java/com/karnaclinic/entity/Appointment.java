package com.karnaclinic.entity;

import jakarta.persistence.*;

import lombok.*;

import java.time.LocalDate;
import java.time.LocalDateTime;

@Entity
@Table(name = "appointments")

@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
@Builder

public class Appointment {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(
            unique = true,
            nullable = false
    )
    private String appointmentId;

    private String fullName;

    private Integer age;

    private String phone;

    private String email;

    @Column(columnDefinition = "TEXT")
    private String issue;

    @Column(columnDefinition = "TEXT")
    private String investigations;

    private LocalDate appointmentDate;

    private String slot;

    private Boolean consent;

    /**
     * Payment Information
     */
    private String paymentStatus;

    private Integer paymentAmount;

    private String paymentId;

    @Column(name = "razorpay_order_id")
    private String razorpayOrderId;

    private Long doctorId;

    @Column(name = "doctor_name")
    private String doctorName;

    @Column(name = "specialization")
    private String specialization;

    @Column(columnDefinition = "TEXT")
    private String medicalReports;

    @Column(name = "consultant_type")
    private String consultantType;

    @Column(name = "meeting_link")
    private String meetingLink;

    @Column(name = "google_event_id")
    private String googleEventId;

    /**
     * Appointment Status
     * BOOKED
     * COMPLETED
     * CANCELLED
     */
    private String status;

    /**
     * Booking Timestamp
     */
    private LocalDateTime bookedAt;

    /**
     * Appointment Reminder
     *
     * false = reminder has not been sent
     * true  = reminder has already been sent
     */
    @Column(name = "reminder_sent")
    private Boolean reminderSent = false;
}