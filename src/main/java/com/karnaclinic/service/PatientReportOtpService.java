package com.karnaclinic.service;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Locale;
import java.util.Optional;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import com.karnaclinic.entity.Appointment;
import com.karnaclinic.entity.PatientReportOtpChallenge;
import com.karnaclinic.repository.AppointmentRepository;
import com.karnaclinic.repository.PatientReportOtpChallengeRepository;
import com.karnaclinic.security.AuthTokenService;

/**
 * Independent patient identity verification service using single-use, hashed,
 * rate-limited email OTP challenges backed by PostgreSQL and Brevo email
 * (Phase 2.7.2).
 *
 * <p><b>Why this exists:</b> Completing a Razorpay payment does <b>not</b> prove the
 * browser caller is the patient (a third party could pay an order). A patient
 * {@code X-Report-Token} is therefore minted <b>only</b> after BOTH:</p>
 * <ol>
 *   <li>Server-verified payment ({@code SUCCESS}/{@code PAID}) OR legitimate zero-fee
 *       booking ({@code NOT_REQUIRED}), with {@code status != CANCELLED}.</li>
 *   <li>Successful verification of a single-use 6-digit OTP sent to the appointment's
 *       registered email address.</li>
 * </ol>
 *
 * <p>Never logs, returns, or stores plaintext OTP values, raw email addresses, or phone
 * numbers in challenge records or API responses.</p>
 */
@Service
public class PatientReportOtpService {

    public static final int OTP_TTL_SECONDS = 600; // 10 minutes
    public static final int RESEND_COOLDOWN_SECONDS = 60;
    public static final int MAX_CHALLENGES_PER_HOUR = 5;
    public static final int MAX_VERIFY_ATTEMPTS = 5;

    private static final Logger log = LoggerFactory.getLogger(PatientReportOtpService.class);
    private static final SecureRandom SECURE_RANDOM = new SecureRandom();

    private final AppointmentRepository appointmentRepository;
    private final PatientReportOtpChallengeRepository otpRepository;
    private final EmailService emailService;
    private final ReportAccessService reportAccessService;
    private final PlatformTransactionManager transactionManager;
    private final String hmacSecret;
    private final Clock clock;

    @Autowired
    public PatientReportOtpService(
            AppointmentRepository appointmentRepository,
            PatientReportOtpChallengeRepository otpRepository,
            EmailService emailService,
            ReportAccessService reportAccessService,
            PlatformTransactionManager transactionManager,
            @Value("${REPORT_TOKEN_SECRET:}") String hmacSecret) {
        this(
                appointmentRepository,
                otpRepository,
                emailService,
                reportAccessService,
                transactionManager,
                hmacSecret,
                Clock.systemUTC());
    }

    public PatientReportOtpService(
            AppointmentRepository appointmentRepository,
            PatientReportOtpChallengeRepository otpRepository,
            EmailService emailService,
            ReportAccessService reportAccessService,
            PlatformTransactionManager transactionManager,
            String hmacSecret,
            Clock clock) {
        this.appointmentRepository = appointmentRepository;
        this.otpRepository = otpRepository;
        this.emailService = emailService;
        this.reportAccessService = reportAccessService;
        this.transactionManager = transactionManager;
        this.hmacSecret = hmacSecret != null ? hmacSecret : "";
        this.clock = clock != null ? clock : Clock.systemUTC();
    }

    /** Thrown when resend cooldown or hourly challenge quota is exceeded (HTTP 429). */
    public static final class OtpRateLimitException extends RuntimeException {
        public OtpRateLimitException(String message) {
            super(message);
        }
    }

    /** Thrown when OTP is invalid, expired, consumed, exhausted, or contact changed (HTTP 403). */
    public static final class OtpVerificationException extends RuntimeException {
        public OtpVerificationException(String message) {
            super(message);
        }
    }

    /** Thrown when booking is unpaid/failed/cancelled or lacks a registered email (HTTP 409). */
    public static final class OtpIneligibleException extends RuntimeException {
        public OtpIneligibleException(String message) {
            super(message);
        }
    }

    public record OtpRequestResult(boolean emailDispatched, int expiresInSeconds, int cooldownSeconds) {}

    public record OtpVerifyResult(String reportToken, long expiresInSeconds) {}

    /**
     * Generates and emails a 6-digit single-use OTP bound to the appointment and its
     * stored contact identity. Enforces resend cooldown (incl. consumed challenges) and
     * hourly quota <i>before</i> checking the supplied email so {@code 429} vs {@code 200}
     * responses cannot act as an email-matching oracle (P272R-MED-02, P272R-LOW-01).
     *
     * <p><b>Residual timing note:</b> Because Brevo delivery runs synchronously outside
     * the database lock, external network latency remains observable between matching
     * (email sent) and non-matching (no email sent) requests. A future async outbound
     * queue would eliminate that network-level timing difference.</p>
     */
    public OtpRequestResult requestEmailOtp(Long appointmentDbId, String appointmentRef, String suppliedEmail) {
        ensureSecretConfigured();
        if (suppliedEmail == null || suppliedEmail.isBlank() || appointmentRef == null || appointmentRef.isBlank()) {
            throw new IllegalArgumentException("Appointment reference and registered email are required.");
        }

        final String normalizedSuppliedEmail = normalizeEmail(suppliedEmail);
        final LocalDateTime now = nowUtc();
        final String otpCode = generateSixDigitOtp();

        record PrepOutcome(boolean shouldSend, Long challengeId, String recipientEmail, String recipientName, String ref) {}

        TransactionTemplate tx = new TransactionTemplate(transactionManager);
        PrepOutcome prep = tx.execute(status -> {
            Appointment appointment = appointmentRepository.findByIdForUpdate(appointmentDbId)
                    .orElseThrow(() -> new OtpIneligibleException("Verification is not available for this appointment."));

            if (!appointmentRef.trim().equals(appointment.getAppointmentId())) {
                // Generic non-enumerating response without leaking existence.
                return new PrepOutcome(false, null, null, null, null);
            }
            assertEligibleForVerification(appointment);

            String registeredEmail = normalizeEmail(appointment.getEmail());
            if (registeredEmail.isBlank()) {
                throw new OtpIneligibleException(
                        "Email verification is unavailable because no email is registered for this appointment.");
            }

            // Enforce resend cooldown (60s, including consumed challenges so verify+re-request
            // cannot bypass cooldown — P272R-LOW-01) and hourly cap (5 challenges/hour) BEFORE
            // email matching to prevent a 429-vs-200 email-enumeration oracle (P272R-MED-02).
            // Runs inside findByIdForUpdate lock to serialize concurrent OTP requests.
            Optional<PatientReportOtpChallenge> latest = otpRepository
                    .findTopByAppointmentIdOrderByCreatedAtDesc(appointment.getId());
            if (latest.isPresent()
                    && latest.get().getLastSentAt() != null
                    && latest.get().getLastSentAt().plusSeconds(RESEND_COOLDOWN_SECONDS).isAfter(now)) {
                throw new OtpRateLimitException("Please wait 60 seconds before requesting another verification code.");
            }
            long sentLastHour = otpRepository.countByAppointmentIdAndCreatedAtAfter(
                    appointment.getId(), now.minusHours(1));
            if (sentLastHour >= MAX_CHALLENGES_PER_HOUR) {
                throw new OtpRateLimitException("Too many verification code requests. Please try again later.");
            }

            // Constant-time email comparison plus equalized HMAC work reduces local CPU
            // timing differences between matching and non-matching email addresses.
            boolean emailMatches = MessageDigest.isEqual(
                    registeredEmail.getBytes(StandardCharsets.UTF_8),
                    normalizedSuppliedEmail.getBytes(StandardCharsets.UTF_8));
            String contactFp = computeContactFingerprint(appointment);
            String otpHash = computeOtpHash(appointment.getAppointmentId(), contactFp, otpCode);
            if (!emailMatches) {
                log.info("Patient report OTP request ignored (contact mismatch): appointmentId={}",
                        appointment.getAppointmentId());
                return new PrepOutcome(false, null, null, null, null);
            }

            // Invalidate any prior unconsumed challenge so only the newest OTP is valid.
            List<PatientReportOtpChallenge> openChallenges =
                    otpRepository.findByAppointmentIdAndConsumedAtIsNull(appointment.getId());
            for (PatientReportOtpChallenge prev : openChallenges) {
                prev.setConsumedAt(now);
                otpRepository.save(prev);
            }

            PatientReportOtpChallenge challenge = PatientReportOtpChallenge.builder()
                    .appointmentId(appointment.getId())
                    .contactFingerprint(contactFp)
                    .otpHash(otpHash)
                    .attemptCount(0)
                    .maxAttempts(MAX_VERIFY_ATTEMPTS)
                    .expiresAt(now.plusSeconds(OTP_TTL_SECONDS))
                    .consumedAt(null)
                    .lastSentAt(now)
                    .createdAt(now)
                    .build();
            PatientReportOtpChallenge saved = otpRepository.save(challenge);
            Long challengeId = saved != null && saved.getId() != null ? saved.getId() : challenge.getId();

            return new PrepOutcome(
                    true,
                    challengeId,
                    appointment.getEmail().trim(),
                    appointment.getFullName(),
                    appointment.getAppointmentId());
        });

        // External Brevo email call executes strictly OUTSIDE database row lock.
        if (prep != null && prep.shouldSend()) {
            boolean sent = emailService.sendPatientReportOtpEmail(
                    prep.recipientEmail(), prep.recipientName(), prep.ref(), otpCode);
            if (!sent) {
                // P272R-LOW-02: Delete only the exact undelivered challenge so failed Brevo
                // sends never consume the 60s resend cooldown or 5/hour quota.
                if (prep.challengeId() != null) {
                    try {
                        tx.executeWithoutResult(s -> otpRepository.deleteById(prep.challengeId()));
                    } catch (Exception cleanupEx) {
                        log.warn("Unable to remove undelivered OTP challenge: appointmentId={}, errorType={}",
                                prep.ref(), cleanupEx.getClass().getSimpleName());
                    }
                }
                log.warn("Patient report OTP email delivery failed: appointmentId={}", prep.ref());
                throw new IllegalStateException("Unable to deliver verification email right now. Please try again.");
            }
            log.info("Patient report OTP email sent: appointmentId={}", prep.ref());
            return new OtpRequestResult(true, OTP_TTL_SECONDS, RESEND_COOLDOWN_SECONDS);
        }

        // Always return generic response on mismatch to prevent email/appointment enumeration.
        return new OtpRequestResult(false, OTP_TTL_SECONDS, RESEND_COOLDOWN_SECONDS);
    }

    /**
     * Verifies a patient's single-use 6-digit email OTP under a row lock, confirms
     * payment/booking eligibility AND unchanged contact identity, marks the challenge
     * consumed, and mints a dedicated 24-hour {@code X-Report-Token}.
     */
    public OtpVerifyResult verifyEmailOtp(
            Long appointmentDbId,
            String appointmentRef,
            String suppliedEmail,
            String suppliedOtp) {
        ensureSecretConfigured();
        if (suppliedOtp == null || !suppliedOtp.trim().matches("^[0-9]{6}$")) {
            throw new OtpVerificationException("Invalid verification code.");
        }
        if (suppliedEmail == null || suppliedEmail.isBlank() || appointmentRef == null || appointmentRef.isBlank()) {
            throw new OtpVerificationException("Invalid verification request.");
        }

        final String normalizedSuppliedEmail = normalizeEmail(suppliedEmail);
        final String trimmedOtp = suppliedOtp.trim();
        final LocalDateTime now = nowUtc();

        record VerifyOutcome(boolean success, String failureReason, Appointment appointment) {}

        // Persist attemptCount increment even when rejecting an invalid OTP so brute force
        // is strictly capped across concurrent requests and restarts!
        TransactionTemplate tx = new TransactionTemplate(transactionManager);
        VerifyOutcome outcome = tx.execute(status -> {
            Appointment appointment = appointmentRepository.findByIdForUpdate(appointmentDbId)
                    .orElse(null);
            if (appointment == null || !appointmentRef.trim().equals(appointment.getAppointmentId())) {
                return new VerifyOutcome(false, "Invalid verification code.", null);
            }
            assertEligibleForVerification(appointment);

            PatientReportOtpChallenge challenge = otpRepository
                    .findTopByAppointmentIdAndConsumedAtIsNullOrderByCreatedAtDesc(appointment.getId())
                    .orElse(null);
            if (challenge == null) {
                return new VerifyOutcome(false, "No active verification code found. Please request a new code.", null);
            }
            if (challenge.getExpiresAt().isBefore(now)) {
                challenge.setConsumedAt(now);
                otpRepository.save(challenge);
                return new VerifyOutcome(false, "Verification code has expired. Please request a new code.", null);
            }
            if (challenge.getAttemptCount() >= challenge.getMaxAttempts()) {
                challenge.setConsumedAt(now);
                otpRepository.save(challenge);
                return new VerifyOutcome(false, "Too many failed attempts. Please request a new code.", null);
            }

            // Re-verify contact fingerprint against CURRENT DB record so contact edits
            // cannot bypass identity verification!
            String currentFp = computeContactFingerprint(appointment);
            boolean fpMatches = MessageDigest.isEqual(
                    currentFp.getBytes(StandardCharsets.UTF_8),
                    challenge.getContactFingerprint().getBytes(StandardCharsets.UTF_8));
            String registeredEmail = normalizeEmail(appointment.getEmail());
            boolean emailMatches = !registeredEmail.isBlank() && MessageDigest.isEqual(
                    registeredEmail.getBytes(StandardCharsets.UTF_8),
                    normalizedSuppliedEmail.getBytes(StandardCharsets.UTF_8));

            if (!fpMatches || !emailMatches) {
                challenge.setAttemptCount(challenge.getAttemptCount() + 1);
                if (challenge.getAttemptCount() >= challenge.getMaxAttempts()) {
                    challenge.setConsumedAt(now);
                }
                otpRepository.save(challenge);
                return new VerifyOutcome(false, "Contact details no longer match this verification code.", null);
            }

            String expectedHash = computeOtpHash(appointment.getAppointmentId(), currentFp, trimmedOtp);
            boolean codeMatches = MessageDigest.isEqual(
                    expectedHash.getBytes(StandardCharsets.UTF_8),
                    challenge.getOtpHash().getBytes(StandardCharsets.UTF_8));

            if (!codeMatches) {
                challenge.setAttemptCount(challenge.getAttemptCount() + 1);
                if (challenge.getAttemptCount() >= challenge.getMaxAttempts()) {
                    challenge.setConsumedAt(now);
                }
                otpRepository.save(challenge);
                return new VerifyOutcome(false, "Invalid verification code.", null);
            }

            // Single-use replay protection: consume immediately before minting token.
            challenge.setConsumedAt(now);
            otpRepository.save(challenge);
            return new VerifyOutcome(true, null, appointment);
        });

        if (outcome == null || !outcome.success()) {
            throw new OtpVerificationException(
                    outcome != null && outcome.failureReason() != null
                            ? outcome.failureReason()
                            : "Invalid verification code.");
        }

        String reportToken = reportAccessService.generatePatientReportToken(outcome.appointment());
        if (reportToken == null || reportToken.isBlank()) {
            throw new IllegalStateException("Report access service is not configured.");
        }
        log.info("Patient report OTP verified and token issued: appointmentId={}",
                outcome.appointment().getAppointmentId());
        return new OtpVerifyResult(reportToken, ReportAccessService.DEFAULT_TOKEN_TTL_SECONDS);
    }

    private void assertEligibleForVerification(Appointment appointment) {
        if ("CANCELLED".equalsIgnoreCase(appointment.getStatus())) {
            throw new OtpIneligibleException("Cancelled appointments are not eligible for report verification.");
        }
        String payment = appointment.getPaymentStatus() != null
                ? appointment.getPaymentStatus().trim().toUpperCase(Locale.ENGLISH)
                : "";
        boolean eligiblePayment = "SUCCESS".equals(payment)
                || "PAID".equals(payment)
                || "NOT_REQUIRED".equals(payment);
        if (!eligiblePayment) {
            throw new OtpIneligibleException(
                    "Payment must be verified before requesting medical report access.");
        }
    }

    private void ensureSecretConfigured() {
        if (hmacSecret.getBytes(StandardCharsets.UTF_8).length < AuthTokenService.MIN_SECRET_BYTES) {
            throw new IllegalStateException("Report verification service is not configured.");
        }
    }

    private String generateSixDigitOtp() {
        int code = 100_000 + SECURE_RANDOM.nextInt(900_000);
        return Integer.toString(code);
    }

    private String normalizeEmail(String email) {
        return email == null ? "" : email.trim().toLowerCase(Locale.ENGLISH).replace("|", "");
    }

    private String computeContactFingerprint(Appointment appointment) {
        String email = normalizeEmail(appointment.getEmail());
        String phone = appointment.getPhone() == null ? "" : appointment.getPhone().replaceAll("[^0-9+]", "");
        return hmacHex("otp-contact|" + appointment.getAppointmentId().trim() + "|" + email + "|" + phone);
    }

    private String computeOtpHash(String appointmentRef, String contactFingerprint, String otpCode) {
        return hmacHex("otp-code|" + appointmentRef.trim() + "|" + contactFingerprint + "|" + otpCode);
    }

    private String hmacHex(String data) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(hmacSecret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            byte[] digest = mac.doFinal(data.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder(64);
            for (byte b : digest) {
                sb.append(String.format("%02x", b));
            }
            return sb.toString();
        } catch (Exception ex) {
            throw new IllegalStateException("Unable to compute verification hash.");
        }
    }

    private LocalDateTime nowUtc() {
        return LocalDateTime.now(clock.withZone(ZoneOffset.UTC));
    }
}
