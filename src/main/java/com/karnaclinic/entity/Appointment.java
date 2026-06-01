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

    /**
     * Uploaded Screenshot Name / Path
     */
    private String paymentScreenshot;
    
    @Column(columnDefinition = "TEXT")
    private String medicalReports;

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
}