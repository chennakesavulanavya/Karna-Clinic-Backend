package com.karnaclinic.repository;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;

import org.springframework.data.jpa.repository.JpaRepository;

import com.karnaclinic.entity.PatientReportOtpChallenge;

/** Repository managing rate-limited, single-use patient report OTP challenges. */
public interface PatientReportOtpChallengeRepository extends JpaRepository<PatientReportOtpChallenge, Long> {

    Optional<PatientReportOtpChallenge> findTopByAppointmentIdAndConsumedAtIsNullOrderByCreatedAtDesc(
            Long appointmentId);

    /** Returns the most recent challenge regardless of consumed state (enforces 60s cooldown). */
    Optional<PatientReportOtpChallenge> findTopByAppointmentIdOrderByCreatedAtDesc(Long appointmentId);

    List<PatientReportOtpChallenge> findByAppointmentIdAndConsumedAtIsNull(Long appointmentId);

    long countByAppointmentIdAndCreatedAtAfter(Long appointmentId, LocalDateTime since);
}
