package com.karnaclinic.controller;

import java.util.Map;

import org.springframework.http.CacheControl;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import com.karnaclinic.service.PatientReportOtpService;
import com.karnaclinic.service.PatientReportOtpService.OtpIneligibleException;
import com.karnaclinic.service.PatientReportOtpService.OtpRateLimitException;
import com.karnaclinic.service.PatientReportOtpService.OtpRequestResult;
import com.karnaclinic.service.PatientReportOtpService.OtpVerificationException;
import com.karnaclinic.service.PatientReportOtpService.OtpVerifyResult;

import lombok.RequiredArgsConstructor;

/**
 * Endpoints for independent patient email OTP verification before issuing a dedicated
 * {@code X-Report-Token} (Phase 2.7.2).
 *
 * <p>Never returns OTP values in API responses, URLs, or logs. Returns the minted
 * {@code X-Report-Token} strictly in a {@code no-store} response header after both
 * server-side payment eligibility and single-use OTP verification succeed.</p>
 */
@RestController
@RequestMapping("/api/appointments/{id}/reports/verification")
@RequiredArgsConstructor
public class PatientReportVerificationController {

    private final PatientReportOtpService otpService;

    @PostMapping("/request")
    public ResponseEntity<?> requestOtp(
            @PathVariable Long id,
            @RequestBody Map<String, String> body) {
        try {
            String appointmentRef = body != null ? body.get("appointmentId") : null;
            String email = body != null ? body.get("email") : null;
            OtpRequestResult result = otpService.requestEmailOtp(id, appointmentRef, email);
            return noStore(HttpStatus.OK)
                    .body(Map.of(
                            "status", "OTP_REQUESTED",
                            "message", "If the email matches this eligible appointment, a 6-digit verification code has been sent.",
                            "expiresInSeconds", result.expiresInSeconds(),
                            "cooldownSeconds", result.cooldownSeconds()));
        } catch (IllegalArgumentException ex) {
            return ResponseEntity.badRequest().body(ex.getMessage());
        } catch (OtpRateLimitException ex) {
            return ResponseEntity.status(HttpStatus.TOO_MANY_REQUESTS).body(ex.getMessage());
        } catch (OtpIneligibleException ex) {
            return ResponseEntity.status(HttpStatus.CONFLICT).body(ex.getMessage());
        } catch (IllegalStateException ex) {
            return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).body(ex.getMessage());
        }
    }

    @PostMapping("/verify")
    public ResponseEntity<?> verifyOtp(
            @PathVariable Long id,
            @RequestBody Map<String, String> body) {
        try {
            String appointmentRef = body != null ? body.get("appointmentId") : null;
            String email = body != null ? body.get("email") : null;
            String otp = body != null ? body.get("otp") : null;
            OtpVerifyResult result = otpService.verifyEmailOtp(id, appointmentRef, email, otp);
            return noStore(HttpStatus.OK)
                    .header(MedicalReportController.TOKEN_HEADER, result.reportToken())
                    .body(Map.of(
                            "status", "VERIFIED",
                            "expiresInSeconds", result.expiresInSeconds()));
        } catch (OtpVerificationException ex) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN).body(ex.getMessage());
        } catch (OtpIneligibleException ex) {
            return ResponseEntity.status(HttpStatus.CONFLICT).body(ex.getMessage());
        } catch (IllegalStateException ex) {
            return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).body(ex.getMessage());
        }
    }

    private ResponseEntity.BodyBuilder noStore(HttpStatus status) {
        return ResponseEntity.status(status)
                .cacheControl(CacheControl.noStore())
                .header(HttpHeaders.PRAGMA, "no-cache")
                .header("Referrer-Policy", "no-referrer");
    }
}
