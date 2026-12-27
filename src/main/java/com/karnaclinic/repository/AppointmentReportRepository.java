package com.karnaclinic.repository;

import java.util.List;
import java.util.Optional;

import org.springframework.data.jpa.repository.JpaRepository;

import com.karnaclinic.entity.AppointmentReport;

/**
 * Spring Data JPA repository for {@link AppointmentReport} metadata rows.
 * Scopes lookups strictly by {@code appointmentId} to prevent cross-appointment IDOR.
 */
public interface AppointmentReportRepository extends JpaRepository<AppointmentReport, Long> {

    List<AppointmentReport> findByAppointmentIdAndStatusOrderByCreatedAtAsc(Long appointmentId, String status);

    Optional<AppointmentReport> findByReportIdAndAppointmentIdAndStatus(
            String reportId,
            Long appointmentId,
            String status);

    long countByAppointmentIdAndStatus(Long appointmentId, String status);
}
