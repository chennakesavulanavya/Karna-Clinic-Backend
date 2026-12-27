package com.karnaclinic.controller;

import java.nio.charset.StandardCharsets;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;

import com.karnaclinic.dto.PaymentOrderRequestDTO;
import com.karnaclinic.dto.PaymentOrderResponseDTO;
import com.karnaclinic.entity.Appointment;
import com.karnaclinic.service.RazorpayService;
import com.karnaclinic.service.ReportAccessService;

import com.karnaclinic.dto.PaymentVerifyDTO;

import jakarta.validation.Valid;
import org.springframework.beans.factory.annotation.Autowired;

/**
 * REST controller exposing Razorpay order creation, client-side signature verification,
 * and asynchronous webhook processing under {@code /api/payment}.
 *
 * <p>Architectural role: Orchestrates payment API calls by delegating cryptographic
 * verification and Razorpay SDK calls to {@link RazorpayService}.</p>
 */
@RestController
@RequestMapping("/api/payment")
public class PaymentController {

    private static final Logger log = LoggerFactory.getLogger(PaymentController.class);
    static final int MAX_WEBHOOK_BODY_BYTES = 1_048_576; // 1 MB hard cap (P26BR-MED-02)

    private final RazorpayService razorpayService;
    private final ReportAccessService reportAccessService;

    @Autowired
    public PaymentController(
            RazorpayService razorpayService,
            ReportAccessService reportAccessService) {
        this.razorpayService = razorpayService;
        this.reportAccessService = reportAccessService;
    }

    /** Backwards-compatible constructor used by existing unit tests. */
    public PaymentController(RazorpayService razorpayService) {
        this(razorpayService, new ReportAccessService(""));
    }

    /**
     * Creates a Razorpay order ({@code POST /api/payment/create-order}).
     *
     * <p><b>Security limitation:</b> Forwards the client-supplied {@code amount} in
     * {@link PaymentOrderRequestDTO} to {@link RazorpayService#createOrder} without
     * looking up the authoritative consultation fee server-side.</p>
     */
    @PostMapping("/create-order")
    public ResponseEntity<?> createOrder(
            @Valid @RequestBody PaymentOrderRequestDTO request) {
        try {
            return ResponseEntity.ok(razorpayService.createOrder(request));
        } catch (IllegalArgumentException ex) {
            return ResponseEntity.badRequest().body(ex.getMessage());
        } catch (IllegalStateException ex) {
            return ResponseEntity.status(HttpStatus.CONFLICT).body(ex.getMessage());
        }
    }

    /**
     * Admin-only reconciliation for {@code AMBIGUOUS} or expired-lease Razorpay order
     * attempts (P26R-HIGH-02). Queries Razorpay Orders API by {@code receipt} — never
     * treats order presence as proof of payment.
     */
    @PreAuthorize("hasRole('ADMIN')")
    @PostMapping("/admin/orders/{appointmentId}/reconcile")
    public ResponseEntity<?> reconcileOrder(@PathVariable String appointmentId) {
        try {
            return ResponseEntity.ok(razorpayService.reconcileOrderByReceipt(appointmentId));
        } catch (IllegalArgumentException ex) {
            return ResponseEntity.badRequest().body(ex.getMessage());
        } catch (IllegalStateException ex) {
            return ResponseEntity.status(HttpStatus.CONFLICT).body(ex.getMessage());
        }
    }

    /**
     * Verifies the Razorpay Checkout signature returned to the browser
     * ({@code POST /api/payment/verify}).
     *
     * <p><b>Security rule (Phase 2.7.2):</b> Paying for an appointment does <b>not</b>
     * independently prove the browser caller is the patient. This endpoint intentionally
     * does <b>not</b> emit {@code X-Report-Token}; patients obtain a report token only
     * after independent email OTP verification via
     * {@code /api/appointments/{id}/reports/verification/*}.</p>
     *
     * @param request order ID, payment ID, and HMAC-SHA256 signature from Razorpay Checkout
     * @return HTTP 200 {@code "PAYMENT_VERIFIED"} or HTTP 400 {@code "PAYMENT_VERIFICATION_FAILED"}
     */
    @PostMapping("/verify")
    public ResponseEntity<?> verifyPayment(
            @RequestBody PaymentVerifyDTO request) {
        try {
            razorpayService.verifyAndFinalizePayment(request);
            return ResponseEntity.ok()
                    .cacheControl(CacheControl.noStore())
                    .header(HttpHeaders.PRAGMA, "no-cache")
                    .header("Referrer-Policy", "no-referrer")
                    .body("PAYMENT_VERIFIED");
        } catch (IllegalArgumentException ex) {
            return ResponseEntity
                    .badRequest()
                    .body(ex.getMessage());
        }
    }
    
    /**
     * Receives server-to-server Razorpay webhook events ({@code POST /api/payment/webhook}).
     *
     * <p>Reads the exact raw request bytes so HMAC-SHA256 verification against
     * {@code X-Razorpay-Signature} matches Razorpay's wire payload without charset
     * re-encoding or JSON re-serialization. Never logs raw payloads or PII (P23-HIGH-03).</p>
     */
    @PostMapping("/webhook")
    public ResponseEntity<String> razorpayWebhook(
            @RequestBody(required = false) byte[] rawPayload,
            @RequestHeader(value = "X-Razorpay-Signature", required = false)
            String signature) {

        if (rawPayload == null || rawPayload.length == 0) {
            log.warn("Razorpay webhook rejected: empty body.");
            return ResponseEntity
                    .status(HttpStatus.BAD_REQUEST)
                    .body("Empty webhook body");
        }
        if (rawPayload.length > MAX_WEBHOOK_BODY_BYTES) {
            log.warn("Razorpay webhook rejected: payload too large.");
            return ResponseEntity
                    .status(HttpStatus.PAYLOAD_TOO_LARGE)
                    .body("Webhook payload exceeds limit");
        }

        // Reject unsigned calls immediately before parsing or modifying database state.
        if (signature == null || signature.isBlank()) {
            log.warn("Razorpay webhook rejected: missing signature.");
            return ResponseEntity
                    .status(HttpStatus.UNAUTHORIZED)
                    .body("Missing webhook signature");
        }

        // Delegates HMAC-SHA256 + constant-time comparison over exact raw bytes.
        boolean validSignature = razorpayService.verifyWebhookSignature(rawPayload, signature);
        if (!validSignature) {
            log.warn("Razorpay webhook rejected: invalid signature.");
            return ResponseEntity
                    .status(HttpStatus.UNAUTHORIZED)
                    .body("Invalid webhook signature");
        }

        try {
            razorpayService.processWebhook(new String(rawPayload, StandardCharsets.UTF_8));
            return ResponseEntity.ok("WEBHOOK_RECEIVED");
        } catch (IllegalArgumentException ex) {
            log.warn("Razorpay webhook rejected: validation failure.");
            return ResponseEntity.status(HttpStatus.BAD_REQUEST).body("Invalid webhook payload");
        }
    }
}