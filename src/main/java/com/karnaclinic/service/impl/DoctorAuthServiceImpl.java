package com.karnaclinic.service.impl;

import java.time.LocalDateTime;

import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;

import com.karnaclinic.dto.DoctorLoginRequestDTO;
import com.karnaclinic.dto.DoctorLoginResponseDTO;
import com.karnaclinic.entity.Doctor;
import com.karnaclinic.repository.DoctorRepository;
import com.karnaclinic.security.AuthTokenService;
import com.karnaclinic.service.DoctorAuthService;

/**
 * Concrete implementation of {@link DoctorAuthService} verifying doctor/admin credentials
 * against BCrypt password hashes stored in PostgreSQL.
 *
 * <p>Architectural role: Service implementation injected into {@code DoctorAuthController}.
 * Uses constructor injection for {@link DoctorRepository} and Spring Security's
 * {@link PasswordEncoder} bean (from {@code PasswordConfig}).</p>
 *
 * <p><b>Current auth limitations:</b></p>
 * <ul>
 *   <li>Returns profile metadata without issuing a signed JWT or server-side session token.</li>
 *   <li>Throws a distinct message ({@code "Doctor account is inactive."}) for disabled
 *       accounts versus {@code "Invalid email or password"}, which can enable account
 *       status enumeration.</li>
 * </ul>
 */
@Service
public class DoctorAuthServiceImpl
        implements DoctorAuthService {

    private final DoctorRepository doctorRepository;

    private final PasswordEncoder passwordEncoder;

    private final AuthTokenService authTokenService;

    public DoctorAuthServiceImpl(
            DoctorRepository doctorRepository,
            PasswordEncoder passwordEncoder,
            AuthTokenService authTokenService) {

        this.doctorRepository = doctorRepository;
        this.passwordEncoder = passwordEncoder;
        this.authTokenService = authTokenService;
    }

    /**
     * Verifies doctor/admin login credentials using BCrypt hash matching.
     *
     * @param request email and plaintext password submitted by the client
     * @return safe {@link DoctorLoginResponseDTO} excluding {@code passwordHash}
     * @throws RuntimeException if email is missing, account is inactive, or password mismatches
     */
    @Override
    public DoctorLoginResponseDTO login(
            DoctorLoginRequestDTO request) {

        Doctor doctor = doctorRepository
                .findByEmail(request.getEmail())
                .orElseThrow(() ->
                        new RuntimeException(
                                "Invalid email or password"));

        if (!Boolean.TRUE.equals(doctor.getActive())) {

            throw new RuntimeException(
                    "Doctor account is inactive.");
        }

        if (!passwordEncoder.matches(
                request.getPassword(),
                doctor.getPasswordHash())) {

            throw new RuntimeException(
                    "Invalid email or password");
        }

        String role = doctor.getRole() != null ? doctor.getRole().name() : "DOCTOR";
        boolean isAdmin = Boolean.TRUE.equals(doctor.getIsAdmin());
        // Fail closed BEFORE updating lastLogin when a doctor row is inconsistently marked
        // role=ADMIN without is_admin=TRUE, matching BearerTokenAuthFilter (Phase 3.5.43).
        if ("ADMIN".equals(role) && !isAdmin) {
            throw new RuntimeException("Invalid email or password");
        }

        doctor.setLastLogin(LocalDateTime.now());

        doctorRepository.save(doctor);

        // Bind token subject strictly to the numeric doctor ID so controllers can verify ownership.
        String token = authTokenService.issueToken(String.valueOf(doctor.getId()), role);

        return new DoctorLoginResponseDTO(

                doctor.getId(),

                doctor.getFullName(),

                doctor.getEmail(),

                doctor.getPhone(),

                doctor.getSpecialization(),

                doctor.getQualification(),

                doctor.getExperience(),

                doctor.getBio(),

                doctor.getImageUrl(),

                doctor.getConsultationFee(),

                role,

                token,

                isAdmin);
    }

}