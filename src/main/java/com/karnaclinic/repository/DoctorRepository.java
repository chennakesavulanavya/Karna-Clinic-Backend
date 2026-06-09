package com.karnaclinic.repository;

import com.karnaclinic.entity.Doctor;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;

public interface DoctorRepository extends JpaRepository<Doctor, Long> {

    List<Doctor> findByAvailableTrueOrderByDisplayOrderAsc();

    List<Doctor> findAllByOrderByDisplayOrderAsc();
}