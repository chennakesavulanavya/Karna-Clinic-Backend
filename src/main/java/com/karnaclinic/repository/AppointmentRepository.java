package com.karnaclinic.repository;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import java.util.List;

import com.karnaclinic.entity.Appointment;

public interface AppointmentRepository
        extends JpaRepository<Appointment, Long> {

    Long countByStatus(
            String status
    );

    @Query(
      "SELECT COUNT(a) FROM Appointment a"
    )
    Long getTotalAppointments();
    List<Appointment> findTop5ByOrderByBookedAtDesc();
    List<Appointment> findAllByOrderByBookedAtDesc();

}