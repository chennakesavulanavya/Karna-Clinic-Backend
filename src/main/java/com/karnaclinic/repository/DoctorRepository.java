package com.karnaclinic.repository;

import com.karnaclinic.entity.Doctor;
import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.List;
import java.util.Optional;

/**
 * Spring Data JPA repository for querying and persisting {@link Doctor} entities.
 *
 * <p>Architectural role: Data-access layer used by {@code DoctorServiceImpl},
 * {@code DoctorAuthServiceImpl}, and {@code AppointmentService}. Spring derives SQL queries
 * automatically from method naming conventions.</p>
 */
public interface DoctorRepository extends JpaRepository<Doctor, Long> {

    /**
     * Acquires a {@code PESSIMISTIC_WRITE} lock on the parent doctor row to serialize
     * concurrent empty-slot bookings for that doctor across application instances
     * (P25-HIGH-02). Locking the existing parent row prevents the phantom-insert race
     * that occurs when locking non-existent {@code appointments} rows.
     */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT d FROM Doctor d WHERE d.id = :id")
    Optional<Doctor> findByIdForUpdate(@Param("id") Long id);

    /** Returns only doctors marked {@code available = true}, ordered for public display. */
    List<Doctor> findByAvailableTrueOrderByDisplayOrderAsc();

    /** Returns only active AND available doctors ordered for patient booking discovery (Phase 3.5.12). */
    List<Doctor> findByActiveTrueAndAvailableTrueOrderByDisplayOrderAsc();

    /** Returns all doctors (including unavailable ones) sorted by {@code displayOrder} for admin views. */
    List<Doctor> findAllByOrderByDisplayOrderAsc();
    
    /** Looks up a doctor/admin account by unique login email during authentication and creation. */
    Optional<Doctor> findByEmail(String email);
    
    /** Finds the doctor record flagged with {@code isAdmin = true} (used for admin-doctor views). */
    Optional<Doctor> findByIsAdminTrue();
}