package com.karnaclinic.entity;

import jakarta.persistence.*;
import lombok.*;

import java.time.LocalDateTime;

@Entity
@Table(name = "doctors")
@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class Doctor {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(nullable = false)
    private String fullName;

    private String specialization;

    private String qualification;

    private String experience;

    @Column(columnDefinition = "TEXT")
    private String bio;

    private String imageUrl;

    private Double consultationFee;

    private Boolean available = true;

    private Integer displayOrder = 0;

    private LocalDateTime createdAt;
    
    
    @Column(unique = true)
    private String email;

    private String phone;

    private String passwordHash;

    private Boolean active = true;

    private LocalDateTime lastLogin;
    
    @Enumerated(EnumType.STRING)
    private DoctorRole role = DoctorRole.DOCTOR;

    @Column(name = "is_admin")
    private Boolean isAdmin = false;

    @PrePersist
    public void prePersist() {
        createdAt = LocalDateTime.now();
    }
}