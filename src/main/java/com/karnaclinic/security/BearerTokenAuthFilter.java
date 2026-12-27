package com.karnaclinic.security;

import java.io.IOException;
import java.util.List;
import java.util.Optional;

import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import com.karnaclinic.entity.AdminSettings;
import com.karnaclinic.entity.Doctor;
import com.karnaclinic.repository.DoctorRepository;
import com.karnaclinic.service.AdminSettingsService;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import lombok.RequiredArgsConstructor;

/**
 * Extracts and verifies {@code Authorization: Bearer <token>} headers once per request.
 *
 * <ul>
 *   <li><b>Doctor accounts (P23-HIGH-05):</b> Re-checks PostgreSQL by indexed PK so
 *       deactivated, deleted, or demoted accounts lose access immediately.</li>
 *   <li><b>Legacy {@code admin_settings} accounts (P26BR-MED-01):</b> Re-checks the
 *       irreversible HMAC credential stamp against current DB credentials so changing
 *       the admin username or password invalidates all existing admin tokens across
 *       every application instance without requiring a database schema migration.</li>
 * </ul>
 */
@Component
@RequiredArgsConstructor
public class BearerTokenAuthFilter extends OncePerRequestFilter {

    private static final String BEARER_PREFIX = "Bearer ";

    private final AuthTokenService authTokenService;
    private final DoctorRepository doctorRepository;
    private final AdminSettingsService adminSettingsService;

    @Override
    protected void doFilterInternal(
            HttpServletRequest request,
            HttpServletResponse response,
            FilterChain filterChain) throws ServletException, IOException {

        String header = request.getHeader("Authorization");
        if (header != null && header.startsWith(BEARER_PREFIX)) {
            String rawToken = header.substring(BEARER_PREFIX.length()).trim();
            authTokenService.verifyToken(rawToken)
                    .filter(this::isPrincipalStillAuthorized)
                    .ifPresent(principal -> {
                        var authorities = List.of(new SimpleGrantedAuthority("ROLE_" + principal.role()));
                        var authentication = new UsernamePasswordAuthenticationToken(
                                principal.subject(),
                                null,
                                authorities);
                        SecurityContextHolder.getContext().setAuthentication(authentication);
                    });
        }

        filterChain.doFilter(request, response);
    }

    private boolean isPrincipalStillAuthorized(AuthTokenService.AuthPrincipal principal) {
        if ("DOCTOR".equals(principal.role())) {
            Long doctorId = parseDoctorId(principal.subject());
            if (doctorId == null) {
                return false;
            }
            Optional<Doctor> doctorOpt = doctorRepository.findById(doctorId);
            if (doctorOpt.isEmpty()) {
                return false;
            }
            Doctor doctor = doctorOpt.get();
            if (!Boolean.TRUE.equals(doctor.getActive())) {
                return false;
            }
            String currentRole = doctor.getRole() != null ? doctor.getRole().name() : "DOCTOR";
            return "DOCTOR".equals(currentRole) || "ADMIN".equals(currentRole);
        }

        if ("ADMIN".equals(principal.role())) {
            if (principal.subject().startsWith("admin:")) {
                try {
                    AdminSettings settings = adminSettingsService.getAdminSettings();
                    return authTokenService.verifyAdminSubjectStamp(
                            principal.subject(),
                            settings.getUsername(),
                            settings.getPassword());
                } catch (Exception ex) {
                    return false;
                }
            }
            Long doctorId = parseDoctorId(principal.subject());
            if (doctorId == null) {
                return false;
            }
            return doctorRepository.findById(doctorId)
                    .filter(d -> Boolean.TRUE.equals(d.getActive()))
                    .filter(d -> d.getRole() != null && "ADMIN".equals(d.getRole().name()))
                    .filter(d -> Boolean.TRUE.equals(d.getIsAdmin()))
                    .isPresent();
        }
        return false;
    }

    private Long parseDoctorId(String subject) {
        try {
            return Long.valueOf(subject);
        } catch (NumberFormatException ex) {
            return null;
        }
    }
}
