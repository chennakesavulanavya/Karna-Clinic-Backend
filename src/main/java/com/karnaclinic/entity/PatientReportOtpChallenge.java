package com.karnaclinic.entity;

import java.time.LocalDateTime;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * Persists hashed, expiring, single-use email OTP challenges required before issuing
 * a patient {@code X-Report-Token} (Phase 2.7.2).
 *
 * <p>Never stores plaintext OTP values, raw email addresses, or phone numbers.</p>
 */
@Entity
@Table(name = "patient_report_otp_challenges")
@Data
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class PatientReportOtpChallenge {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "appointment_id", nullable = false)
    private Long appointmentId;

    @Column(name = "contact_fingerprint", nullable = false, length = 64)
    private String contactFingerprint;

    @Column(name = "otp_hash", nullable = false, length = 64)
    private String otpHash;

    @Builder.Default
    @Column(name = "attempt_count", nullable = false)
    private Integer attemptCount = 0;

    @Builder.Default
    @Column(name = "max_attempts", nullable = false)
    private Integer maxAttempts = 5;

    @Column(name = "expires_at", nullable = false)
    private LocalDateTime expiresAt;

    @Column(name = "consumed_at")
    private LocalDateTime consumedAt;

    @Column(name = "last_sent_at", nullable = false)
    private LocalDateTime lastSentAt;

    @Column(name = "created_at", nullable = false)
    private LocalDateTime createdAt;
}
