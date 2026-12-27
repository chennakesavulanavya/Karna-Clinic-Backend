package com.karnaclinic.service;

import com.karnaclinic.entity.Doctor;
import com.karnaclinic.dto.*;

import java.util.List;

/**
 * Service contract defining doctor directory queries and admin CRUD operations.
 *
 * <p>Architectural role: Interface decoupling {@code DoctorController} from its JPA-backed
 * implementation ({@code DoctorServiceImpl}). Note that {@code DoctorController#getAvailableDoctors}
 * currently bypasses this interface and queries {@code DoctorRepository} directly.</p>
 */
public interface DoctorService {

    Doctor createDoctor(DoctorRequestDTO request);

    Doctor updateDoctor(Long id, DoctorRequestDTO request);

    void deleteDoctor(Long id, String actorSubject);

    Doctor getDoctor(Long id);

    List<Doctor> getAllDoctors();

    List<Doctor> getAvailableDoctors();

    List<Doctor> getActiveAvailableDoctors();

    Doctor toggleAvailability(Long id);

    Doctor setDoctorActive(Long id, boolean active, String actorSubject);
    
    Doctor getAdminDoctor();
}