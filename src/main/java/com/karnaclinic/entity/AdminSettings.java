package com.karnaclinic.entity;

import jakarta.persistence.*;

import lombok.*;

@Entity
@Table(name = "admin_settings")

@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
@Builder

public class AdminSettings {

    @Id
    @GeneratedValue(
            strategy = GenerationType.IDENTITY
    )
    private Long id;

    @Column(nullable = false)
    private String username;

    @Column(nullable = false)
    private String password;
}