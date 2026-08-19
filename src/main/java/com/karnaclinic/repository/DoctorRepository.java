package com.karnaclinic.repository;

import com.karnaclinic.entity.Doctor;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;
import java.util.Optional;

public interface DoctorRepository extends JpaRepository<Doctor, Long> {

    List<Doctor> findByAvailableTrueOrderByDisplayOrderAsc();

    List<Doctor> findAllByOrderByDisplayOrderAsc();
    
    Optional<Doctor> findByEmail(String email);
    
    Optional<Doctor> findByIsAdminTrue();
}