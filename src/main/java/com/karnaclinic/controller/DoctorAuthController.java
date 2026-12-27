package com.karnaclinic.controller;

import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import com.karnaclinic.dto.DoctorLoginRequestDTO;
import com.karnaclinic.dto.DoctorLoginResponseDTO;
import com.karnaclinic.service.DoctorAuthService;

/**
 * REST controller handling doctor and admin portal login under {@code /api/doctor}.
 *
 * <p>Architectural role: Thin authentication entry point delegating credential verification
 * to {@link DoctorAuthService} via explicit constructor injection.</p>
 *
 * <p><b>CORS / auth notes:</b> Global CORS is managed solely by {@code SecurityConfig}
 * ({@code CORS_ALLOWED_ORIGINS}); no controller-level {@code @CrossOrigin} annotation is
 * declared here. Issues stateless custom HMAC-SHA256 Bearer tokens via
 * {@link DoctorAuthService} (Phase 2.2A / 2.7.5).</p>
 */
@RestController
@RequestMapping("/api/doctor")
public class DoctorAuthController {

    private final DoctorAuthService doctorAuthService;

    /**
     * Explicit constructor injection ensures the controller cannot be instantiated without
     * a {@link DoctorAuthService} bean.
     */
    public DoctorAuthController(
            DoctorAuthService doctorAuthService) {

        this.doctorAuthService = doctorAuthService;
    }

    /**
     * Authenticates a doctor/admin account by email and password ({@code POST /api/doctor/login}).
     *
     * @param request login credentials DTO (currently not validated with {@code @Valid})
     * @return HTTP 200 with {@link DoctorLoginResponseDTO} on success, or HTTP 400 with the
     *         raw exception message on failure (note: distinct error messages can enable
     *         account-existence/status enumeration)
     */
    @PostMapping("/login")
    public ResponseEntity<?> login(
            @RequestBody DoctorLoginRequestDTO request) {

        try {

            DoctorLoginResponseDTO response =
                    doctorAuthService.login(request);

            return ResponseEntity.ok(response);

        } catch (RuntimeException ex) {

            // Returns 400 with the exact service exception message rather than a generic 401.
            return ResponseEntity.badRequest()
                    .body(ex.getMessage());
        }

    }

}