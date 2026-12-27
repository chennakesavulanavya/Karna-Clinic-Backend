package com.karnaclinic.service;

import org.json.JSONException;
import org.json.JSONObject;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import com.karnaclinic.dto.PaymentOrderRequestDTO;
import com.karnaclinic.dto.PaymentOrderResponseDTO;
import com.karnaclinic.dto.PaymentVerifyDTO;
import com.karnaclinic.entity.Appointment;
import com.karnaclinic.repository.AppointmentRepository;
import com.razorpay.Order;
import com.razorpay.RazorpayClient;

import java.net.ConnectException;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Clock;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/**
 * Payment gateway service encapsulating Razorpay order creation, client checkout signature
 * verification, HMAC-SHA256 webhook verification, and webhook event processing.
 *
 * <p>Architectural role: Isolates Razorpay SDK calls, cryptographic verification, and
 * webhook JSON parsing from {@code PaymentController}. Secrets are injected from environment
 * properties via {@link Value}.</p>
 *
 * <p><b>Security caveat:</b> {@link #createOrder(PaymentOrderRequestDTO)} currently trusts
 * the client-supplied {@code amount} instead of deriving the authoritative consultation fee
 * from the {@code Doctor} entity on the server.</p>
 */
@Service
public class RazorpayService {

    private static final Logger log = LoggerFactory.getLogger(RazorpayService.class);

    /** Publishable Razorpay Key ID (safe to return to checkout frontend). */
    @Value("${razorpay.key.id}")
    private String keyId;

    /** Private Razorpay Key Secret used for server-side API calls and checkout HMAC verification. */
    @Value("${razorpay.key.secret}")
    private String keySecret;
    
    /** Secret configured in Razorpay Dashboard for verifying {@code X-Razorpay-Signature} webhooks. */
    @Value("${razorpay.webhook.secret}")
    private String webhookSecret;

    static final long ORDER_CREATION_LEASE_SECONDS = 60L;
    static final String ORDER_STATUS_NONE = "NONE";
    static final String ORDER_STATUS_CREATING = "CREATING";
    static final String ORDER_STATUS_CREATED = "CREATED";
    static final String ORDER_STATUS_AMBIGUOUS = "AMBIGUOUS";

    private final AppointmentRepository appointmentRepository;

    private final AppointmentService appointmentService;

    private final PlatformTransactionManager transactionManager;

    private final Clock clock;

    /** Primary Spring constructor enforcing DB-backed concurrency control on order creation. */
    @Autowired
    public RazorpayService(
            AppointmentRepository appointmentRepository,
            AppointmentService appointmentService,
            PlatformTransactionManager transactionManager) {
        this(appointmentRepository, appointmentService, transactionManager, Clock.systemUTC());
    }

    /** Package-private constructor allowing deterministic clock control in unit tests. */
    RazorpayService(
            AppointmentRepository appointmentRepository,
            AppointmentService appointmentService,
            PlatformTransactionManager transactionManager,
            Clock clock) {
        this.appointmentRepository = appointmentRepository;
        this.appointmentService = appointmentService;
        this.transactionManager = transactionManager;
        this.clock = clock != null ? clock : Clock.systemUTC();
    }

    /**
     * Creates (or idempotently returns) a Razorpay order using the authoritative server-side
     * fee resolved from the validated {@code Doctor} entity (P25-HIGH-01).
     *
     * <p><b>3-phase cross-instance concurrency protocol:</b></p>
     * <ol>
     *   <li>Short {@code PESSIMISTIC_WRITE} transaction validates the booking and either
     *       returns an existing {@code CREATED} order idempotently, rejects active
     *       {@code CREATING}/{@code AMBIGUOUS} states with conflict, or acquires a
     *       60-second {@code CREATING} lease and commits.</li>
     *   <li>External Razorpay SDK HTTP call executes <b>outside</b> any DB lock.</li>
     *   <li>Short {@code PESSIMISTIC_WRITE} transaction persists {@code CREATED} (checking
     *       the order ID is not bound to another appointment), resets {@code NONE} on
     *       definite pre-connect failures, or marks {@code AMBIGUOUS} on uncertain failures
     *       so blind retries can never create duplicate active orders.</li>
     * </ol>
     */
    public PaymentOrderResponseDTO createOrder(PaymentOrderRequestDTO request) {
        if (request == null || request.getAppointmentId() == null || request.getAppointmentId().isBlank()) {
            throw new IllegalArgumentException("Appointment ID is required to create Razorpay order.");
        }

        final String appointmentRef = request.getAppointmentId().trim();
        final TransactionTemplate tx = new TransactionTemplate(transactionManager);
        record OrderClaim(String existingOrderId, int authoritativeAmount, boolean shouldCallProvider) {}

        OrderClaim claim = tx.execute(status -> {
            Appointment appointment = appointmentRepository
                    .findByAppointmentIdForUpdate(appointmentRef)
                    .orElseThrow(() -> new IllegalArgumentException("Appointment not found."));

            if ("CANCELLED".equalsIgnoreCase(appointment.getStatus())) {
                throw new IllegalArgumentException("Cancelled appointments cannot accept payment.");
            }
            if ("SUCCESS".equalsIgnoreCase(appointment.getPaymentStatus())
                    || "PAID".equalsIgnoreCase(appointment.getPaymentStatus())
                    || "NOT_REQUIRED".equalsIgnoreCase(appointment.getPaymentStatus())) {
                throw new IllegalStateException("Payment has already been completed for this appointment.");
            }

            // Always derive fee from validated active/available doctor — never trust client amount.
            int authoritativeAmount = appointmentService.resolveAuthoritativeFee(appointment.getDoctorId());
            if (authoritativeAmount <= 0) {
                throw new IllegalArgumentException("Payment is not required for this appointment.");
            }
            if (request.getAmount() != null && request.getAmount() != authoritativeAmount) {
                throw new IllegalArgumentException("Payment amount mismatch with clinic fee.");
            }

            // Already created -> return existing order ID idempotently without hitting Razorpay.
            if (appointment.getRazorpayOrderId() != null && !appointment.getRazorpayOrderId().isBlank()) {
                return new OrderClaim(appointment.getRazorpayOrderId(), authoritativeAmount, false);
            }

            String orderStatus = appointment.getRazorpayOrderStatus();
            LocalDateTime leaseUntil = appointment.getRazorpayOrderLeaseUntil();
            LocalDateTime now = nowUtc();

            if (ORDER_STATUS_AMBIGUOUS.equalsIgnoreCase(orderStatus)) {
                throw new IllegalStateException(
                        "Previous payment order status is uncertain. Please contact support before retrying.");
            }
            if (ORDER_STATUS_CREATING.equalsIgnoreCase(orderStatus)) {
                if (leaseUntil != null && leaseUntil.isAfter(now)) {
                    throw new IllegalStateException(
                            "A payment order is already being created for this appointment. Please wait.");
                }
                // Expired CREATING lease means a previous worker may have reached Razorpay before
                // crashing; fail closed as AMBIGUOUS rather than risking a duplicate order.
                appointment.setRazorpayOrderStatus(ORDER_STATUS_AMBIGUOUS);
                appointment.setRazorpayOrderLeaseUntil(null);
                appointmentRepository.save(appointment);
                throw new IllegalStateException(
                        "Previous payment order attempt timed out. Please contact support before retrying.");
            }

            appointment.setPaymentAmount(authoritativeAmount);
            appointment.setRazorpayOrderStatus(ORDER_STATUS_CREATING);
            appointment.setRazorpayOrderLeaseUntil(now.plusSeconds(ORDER_CREATION_LEASE_SECONDS));
            appointmentRepository.save(appointment);
            return new OrderClaim(null, authoritativeAmount, true);
        });

        if (!claim.shouldCallProvider()) {
            return new PaymentOrderResponseDTO(
                    claim.existingOrderId(),
                    claim.authoritativeAmount(),
                    "INR",
                    keyId);
        }

        // External Razorpay HTTP call runs strictly OUTSIDE the database row lock.
        String createdOrderId;
        try {
            createdOrderId = createProviderOrder(claim.authoritativeAmount(), appointmentRef);
            if (createdOrderId == null || createdOrderId.isBlank()) {
                markOrderAttemptFailure(appointmentRef, true);
                throw new IllegalStateException("Payment provider returned an empty order ID.");
            }
        } catch (IllegalStateException ex) {
            throw ex;
        } catch (Exception ex) {
            boolean ambiguous = isAmbiguousProviderFailure(ex);
            markOrderAttemptFailure(appointmentRef, ambiguous);
            if (ambiguous) {
                throw new IllegalStateException(
                        "Payment order creation timed out or is uncertain. Please verify before retrying.");
            }
            throw new RuntimeException("Unable to create Razorpay order.");
        }

        final String finalOrderId = createdOrderId.trim();
        final int finalAmount = claim.authoritativeAmount();

        try {
            return tx.execute(status -> {
                Optional<Appointment> existingOwner = appointmentRepository.findByRazorpayOrderId(finalOrderId);
                if (existingOwner.isPresent()
                        && !appointmentRef.equals(existingOwner.get().getAppointmentId())) {
                    Appointment current = appointmentRepository.findByAppointmentIdForUpdate(appointmentRef).orElse(null);
                    if (current != null) {
                        current.setRazorpayOrderStatus(ORDER_STATUS_AMBIGUOUS);
                        current.setRazorpayOrderLeaseUntil(null);
                        appointmentRepository.save(current);
                    }
                    throw new IllegalStateException("Razorpay order ID conflict detected.");
                }

                Appointment current = appointmentRepository
                        .findByAppointmentIdForUpdate(appointmentRef)
                        .orElseThrow(() -> new IllegalArgumentException("Appointment not found."));

                current.setRazorpayOrderId(finalOrderId);
                current.setRazorpayOrderStatus(ORDER_STATUS_CREATED);
                current.setRazorpayOrderLeaseUntil(null);
                current.setPaymentAmount(finalAmount);
                appointmentRepository.save(current);

                return new PaymentOrderResponseDTO(
                        finalOrderId,
                        finalAmount,
                        "INR",
                        keyId);
            });
        } catch (DataIntegrityViolationException ex) {
            markOrderAttemptFailure(appointmentRef, true);
            throw new IllegalStateException("Razorpay order ID conflict detected.");
        }
    }

    /**
     * Admin-only reconciliation for {@code AMBIGUOUS} or expired-lease order creation
     * attempts using the supported Razorpay SDK {@code orders.fetchAll(JSONObject)}
     * receipt lookup (P26R-HIGH-02).
     *
     * <p><b>Safety rules:</b> Never creates a new order and never treats order existence
     * as proof of payment. Only recovers when <b>exactly one</b> order matches receipt,
     * authoritative amount (paise), and currency ({@code INR}).</p>
     */
    public Map<String, Object> reconcileOrderByReceipt(String appointmentRefInput) {
        if (appointmentRefInput == null || appointmentRefInput.isBlank()) {
            throw new IllegalArgumentException("Appointment ID is required.");
        }
        final String appointmentRef = appointmentRefInput.trim();
        final TransactionTemplate tx = new TransactionTemplate(transactionManager);

        record ReconcileSnapshot(String status, String existingOrderId, int authoritativeAmount) {}
        ReconcileSnapshot snap = tx.execute(status -> {
            Appointment appt = appointmentRepository.findByAppointmentIdForUpdate(appointmentRef)
                    .orElseThrow(() -> new IllegalArgumentException("Appointment not found."));
            int authoritativeAmount = appointmentService.resolveAuthoritativeFee(appt.getDoctorId());
            if (appt.getRazorpayOrderId() != null && !appt.getRazorpayOrderId().isBlank()) {
                return new ReconcileSnapshot(ORDER_STATUS_CREATED, appt.getRazorpayOrderId(), authoritativeAmount);
            }
            if (ORDER_STATUS_CREATING.equalsIgnoreCase(appt.getRazorpayOrderStatus())
                    && appt.getRazorpayOrderLeaseUntil() != null
                    && appt.getRazorpayOrderLeaseUntil().isAfter(nowUtc())) {
                throw new IllegalStateException(
                        "Order creation lease is still active. Wait before reconciling.");
            }
            return new ReconcileSnapshot(appt.getRazorpayOrderStatus(), null, authoritativeAmount);
        });

        if (ORDER_STATUS_CREATED.equals(snap.status()) && snap.existingOrderId() != null) {
            Map<String, Object> already = new LinkedHashMap<>();
            already.put("appointmentId", appointmentRef);
            already.put("razorpayOrderStatus", ORDER_STATUS_CREATED);
            already.put("orderId", snap.existingOrderId());
            already.put("action", "ALREADY_LINKED");
            return already;
        }

        // External Razorpay lookup runs strictly OUTSIDE DB lock.
        List<Order> matching;
        try {
            matching = findProviderOrdersByReceipt(appointmentRef);
        } catch (Exception ex) {
            throw new IllegalStateException("Unable to reach Razorpay to reconcile order state.");
        }

        long expectedPaise = snap.authoritativeAmount() * 100L;
        List<Order> exactMatches = (matching == null ? List.<Order>of() : matching).stream()
                .filter(o -> o != null
                        && appointmentRef.equals(orderStringField(o, "receipt"))
                        && "INR".equalsIgnoreCase(orderStringField(o, "currency"))
                        && parseOrderAmountPaise(o.get("amount")) == expectedPaise)
                .toList();

        if (exactMatches.isEmpty()) {
            boolean hasReceiptMismatch = matching != null && matching.stream()
                    .anyMatch(o -> o != null && appointmentRef.equals(orderStringField(o, "receipt")));
            if (hasReceiptMismatch) {
                throw new IllegalStateException(
                        "Provider order receipt matched with unexpected amount/currency. Manual review required.");
            }
            tx.executeWithoutResult(status ->
                    appointmentRepository.findByAppointmentIdForUpdate(appointmentRef).ifPresent(appt -> {
                        if (appt.getRazorpayOrderId() == null || appt.getRazorpayOrderId().isBlank()) {
                            appt.setRazorpayOrderStatus(ORDER_STATUS_NONE);
                            appt.setRazorpayOrderLeaseUntil(null);
                            appointmentRepository.save(appt);
                        }
                    }));
            Map<String, Object> cleared = new LinkedHashMap<>();
            cleared.put("appointmentId", appointmentRef);
            cleared.put("razorpayOrderStatus", ORDER_STATUS_NONE);
            cleared.put("action", "RESET_FOR_RETRY");
            return cleared;
        }

        if (exactMatches.size() > 1) {
            throw new IllegalStateException(
                    "Multiple Razorpay orders found for this receipt. Manual dashboard reconciliation required.");
        }

        String recoveredOrderId = orderStringField(exactMatches.get(0), "id");
        if (recoveredOrderId == null || recoveredOrderId.isBlank()) {
            throw new IllegalStateException("Recovered Razorpay order is missing an order ID.");
        }
        try {
            tx.executeWithoutResult(status -> {
                Optional<Appointment> existingOwner = appointmentRepository.findByRazorpayOrderId(recoveredOrderId);
                if (existingOwner.isPresent()
                        && !appointmentRef.equals(existingOwner.get().getAppointmentId())) {
                    throw new IllegalStateException("Recovered Razorpay order belongs to another appointment.");
                }
                Appointment appt = appointmentRepository.findByAppointmentIdForUpdate(appointmentRef)
                        .orElseThrow(() -> new IllegalArgumentException("Appointment not found."));
                appt.setRazorpayOrderId(recoveredOrderId);
                appt.setRazorpayOrderStatus(ORDER_STATUS_CREATED);
                appt.setRazorpayOrderLeaseUntil(null);
                appt.setPaymentAmount(snap.authoritativeAmount());
                appointmentRepository.save(appt);
            });
        } catch (DataIntegrityViolationException ex) {
            throw new IllegalStateException("Recovered Razorpay order ID conflict detected.");
        }

        Map<String, Object> recovered = new LinkedHashMap<>();
        recovered.put("appointmentId", appointmentRef);
        recovered.put("razorpayOrderStatus", ORDER_STATUS_CREATED);
        recovered.put("orderId", recoveredOrderId);
        recovered.put("action", "RECOVERED_EXISTING_ORDER");
        return recovered;
    }

    /**
     * Safely extracts a string field from Razorpay {@link Order} without triggering
     * {@code String.valueOf(char[])} overload resolution on {@code <T> T get(String)}.
     */
    private String orderStringField(Order order, String field) {
        Object raw = order.get(field);
        return raw == null ? null : raw.toString().trim();
    }

    private long parseOrderAmountPaise(Object rawAmount) {
        if (rawAmount instanceof Number num) {
            return num.longValue();
        }
        try {
            return Long.parseLong(rawAmount != null ? rawAmount.toString() : "");
        } catch (Exception ex) {
            return -1L;
        }
    }

    /** Protected provider lookup seam calling Razorpay SDK {@code orders.fetchAll(JSONObject)}. */
    protected List<Order> findProviderOrdersByReceipt(String appointmentRef) throws Exception {
        RazorpayClient razorpay = new RazorpayClient(keyId, keySecret);
        JSONObject params = new JSONObject();
        params.put("receipt", appointmentRef);
        return razorpay.orders.fetchAll(params);
    }

    /** Protected provider call seam allowing deterministic concurrency/timeout tests. */
    protected String createProviderOrder(int authoritativeAmountInr, String appointmentRef) throws Exception {
        RazorpayClient razorpay = new RazorpayClient(keyId, keySecret);
        JSONObject options = new JSONObject();
        options.put("amount", authoritativeAmountInr * 100L);
        options.put("currency", "INR");
        options.put("receipt", appointmentRef);
        options.put("payment_capture", 1);
        Order order = razorpay.orders.create(options);
        return order.get("id");
    }

    private void markOrderAttemptFailure(String appointmentRef, boolean ambiguous) {
        TransactionTemplate tx = new TransactionTemplate(transactionManager);
        tx.executeWithoutResult(status ->
                appointmentRepository.findByAppointmentIdForUpdate(appointmentRef).ifPresent(appt -> {
                    if (appt.getRazorpayOrderId() != null && !appt.getRazorpayOrderId().isBlank()) {
                        return;
                    }
                    appt.setRazorpayOrderStatus(ambiguous ? ORDER_STATUS_AMBIGUOUS : ORDER_STATUS_NONE);
                    appt.setRazorpayOrderLeaseUntil(null);
                    appointmentRepository.save(appt);
                }));
    }

    /**
     * Returns {@code false} only for definite non-created failures (DNS/connect refused
     * or explicit Razorpay 4xx client rejections) where no order could have been persisted.
     * Timeouts, EOF, 5xx, empty responses, and unknown errors fail closed as {@code AMBIGUOUS}.
     */
    static boolean isAmbiguousProviderFailure(Throwable ex) {
        Throwable cursor = ex;
        while (cursor != null) {
            if (cursor instanceof ConnectException || cursor instanceof UnknownHostException) {
                return false;
            }
            String msg = cursor.getMessage();
            if (msg != null) {
                String upper = msg.toUpperCase(Locale.ENGLISH);
                if (upper.contains("BAD_REQUEST_ERROR")
                        || upper.contains("AUTHENTICATION_ERROR")
                        || upper.contains("HTTP 400")
                        || upper.contains("HTTP 401")
                        || upper.contains("HTTP 403")
                        || upper.contains("HTTP 422")) {
                    return false;
                }
            }
            cursor = cursor.getCause();
        }
        return true;
    }

    private LocalDateTime nowUtc() {
        return LocalDateTime.now(clock.withZone(ZoneOffset.UTC));
    }

    /**
     * Verifies a Razorpay Checkout signature AND order-to-appointment association, then
     * idempotently finalizes payment server-side (which triggers Google Meet provisioning).
     *
     * @throws IllegalArgumentException if fields are missing, signature fails, or order does not match
     */
    public Appointment verifyAndFinalizePayment(PaymentVerifyDTO request) {
        if (request == null
                || request.getRazorpayOrderId() == null || request.getRazorpayOrderId().isBlank()
                || request.getRazorpayPaymentId() == null || request.getRazorpayPaymentId().isBlank()
                || request.getRazorpaySignature() == null || request.getRazorpaySignature().isBlank()) {
            throw new IllegalArgumentException("Order ID, payment ID, and signature are required.");
        }

        boolean validSignature = verifyPayment(
                request.getRazorpayOrderId(),
                request.getRazorpayPaymentId(),
                request.getRazorpaySignature());
        if (!validSignature) {
            throw new IllegalArgumentException("PAYMENT_VERIFICATION_FAILED");
        }

        Appointment appointment = appointmentRepository
                .findByRazorpayOrderId(request.getRazorpayOrderId())
                .orElseThrow(() -> new IllegalArgumentException(
                        "No appointment associated with this Razorpay order."));

        if (request.getAppointmentId() != null && !request.getAppointmentId().isBlank()
                && !request.getAppointmentId().equals(appointment.getAppointmentId())) {
            throw new IllegalArgumentException("Razorpay order does not belong to this appointment.");
        }

        if (appointment.getPaymentAmount() == null || appointment.getPaymentAmount() <= 0) {
            throw new IllegalArgumentException("Invalid appointment payment amount.");
        }

        // Delegates to idempotent PESSIMISTIC_WRITE payment finalization (creates Meet once).
        return appointmentService.markPaymentSuccessful(
                request.getRazorpayOrderId(),
                request.getRazorpayPaymentId());
    }

    /**
     * Verifies the HMAC-SHA256 signature computed by Razorpay Checkout using the official
     * Razorpay SDK helper ({@code Utils.verifyPaymentSignature}) and {@code keySecret}.
     *
     * @param razorpayOrderId order ID returned by Razorpay
     * @param razorpayPaymentId payment ID returned by Razorpay Checkout
     * @param razorpaySignature hex signature supplied by Razorpay Checkout
     * @return {@code true} if the signature is valid; {@code false} on mismatch or error
     */
    public boolean verifyPayment(
            String razorpayOrderId,
            String razorpayPaymentId,
            String razorpaySignature) {

        try {

            JSONObject attributes = new JSONObject();

            attributes.put(
                    "razorpay_order_id",
                    razorpayOrderId
            );

            attributes.put(
                    "razorpay_payment_id",
                    razorpayPaymentId
            );

            attributes.put(
                    "razorpay_signature",
                    razorpaySignature
            );

            return com.razorpay.Utils.verifyPaymentSignature(
                    attributes,
                    keySecret
            );

        } catch (Exception e) {
            log.warn(
                    "Razorpay checkout signature verification error: errorType={}",
                    e.getClass().getSimpleName());
            return false;
        }
    }
    
    /**
     * Verifies the authenticity of an incoming Razorpay webhook payload over the exact
     * raw request bytes using HMAC-SHA256 keyed with {@code webhookSecret} and
     * constant-time comparison ({@link MessageDigest#isEqual}) (P23-HIGH-03).
     * Fails closed when {@code webhookSecret} is blank or the header is malformed.
     */
    public boolean verifyWebhookSignature(
            byte[] rawPayload,
            String razorpaySignature) {

        if (webhookSecret == null || webhookSecret.isBlank()
                || rawPayload == null || rawPayload.length == 0
                || razorpaySignature == null) {
            return false;
        }
        String supplied = razorpaySignature.trim().toLowerCase(Locale.ENGLISH);
        if (!supplied.matches("^[0-9a-f]{64}$")) {
            return false;
        }
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            SecretKeySpec secretKeySpec = new SecretKeySpec(
                    webhookSecret.getBytes(StandardCharsets.UTF_8),
                    "HmacSHA256");
            mac.init(secretKeySpec);
            byte[] hash = mac.doFinal(rawPayload);

            StringBuilder generatedSignature = new StringBuilder(64);
            for (byte b : hash) {
                generatedSignature.append(String.format("%02x", b));
            }
            return MessageDigest.isEqual(
                    generatedSignature.toString().getBytes(StandardCharsets.UTF_8),
                    supplied.getBytes(StandardCharsets.UTF_8));
        } catch (Exception e) {
            return false;
        }
    }

    /** Convenience overload delegating UTF-8 bytes to {@link #verifyWebhookSignature(byte[], String)}. */
    public boolean verifyWebhookSignature(String payload, String razorpaySignature) {
        if (payload == null) {
            return false;
        }
        return verifyWebhookSignature(payload.getBytes(StandardCharsets.UTF_8), razorpaySignature);
    }

    /**
     * Parses a signature-verified Razorpay webhook JSON payload and reconciles appointment
     * payment state with strict currency, capture-status, amount, order-association,
     * idempotency, and out-of-order transition checks (P23-HIGH-03).
     *
     * <p>Logs strictly sanitized event/appointment references — never raw payloads,
     * contact details, payment IDs, or tokens.</p>
     */
    public void processWebhook(String payload) {
        if (payload == null || payload.isBlank()) {
            throw new IllegalArgumentException("Webhook payload is empty.");
        }

        JSONObject webhook;
        try {
            webhook = new JSONObject(payload);
        } catch (Exception ex) {
            throw new IllegalArgumentException("Webhook payload is not valid JSON.");
        }

        String event = webhook.optString("event", "");
        log.info("Razorpay webhook received: event={}", event);

        if ("payment.captured".equals(event)) {
            JSONObject paymentObject;
            try {
                paymentObject = webhook
                        .getJSONObject("payload")
                        .getJSONObject("payment")
                        .getJSONObject("entity");
            } catch (JSONException ex) {
                throw new IllegalArgumentException("Malformed webhook payload structure.");
            }

            String paymentId = paymentObject.optString("id", "").trim();
            String razorpayOrderId = paymentObject.optString("order_id", "").trim();
            String currency = paymentObject.optString("currency", "").trim();
            String status = paymentObject.optString("status", "").trim();
            long razorpayAmount = paymentObject.optLong("amount", -1);

            if (paymentId.isBlank() || razorpayOrderId.isBlank() || razorpayAmount <= 0) {
                throw new IllegalArgumentException("Webhook payment fields are missing or invalid.");
            }
            if (!"INR".equalsIgnoreCase(currency)) {
                throw new IllegalArgumentException("Unsupported webhook payment currency.");
            }
            if (!"captured".equalsIgnoreCase(status)) {
                throw new IllegalArgumentException("Webhook payment entity is not captured.");
            }

            Appointment appointment = appointmentRepository
                    .findByRazorpayOrderId(razorpayOrderId)
                    .orElseThrow(() -> new IllegalArgumentException(
                            "No appointment associated with webhook order."));

            if (!razorpayOrderId.equals(appointment.getRazorpayOrderId())) {
                throw new IllegalArgumentException("Webhook order association mismatch.");
            }
            if (appointment.getPaymentAmount() == null || appointment.getPaymentAmount() <= 0) {
                throw new IllegalArgumentException("Appointment payment amount is invalid.");
            }
            long expectedAmount = appointment.getPaymentAmount() * 100L;
            if (razorpayAmount != expectedAmount) {
                throw new IllegalArgumentException("Webhook payment amount mismatch.");
            }

            // Never revive a cancelled appointment from a late webhook capture.
            if ("CANCELLED".equalsIgnoreCase(appointment.getStatus())) {
                log.warn(
                        "Ignoring late payment.captured for cancelled appointment: appointmentId={}",
                        appointment.getAppointmentId());
                return;
            }

            // Idempotency & out-of-order guard for already-paid appointments.
            if ("SUCCESS".equalsIgnoreCase(appointment.getPaymentStatus())
                    || "PAID".equalsIgnoreCase(appointment.getPaymentStatus())
                    || "NOT_REQUIRED".equalsIgnoreCase(appointment.getPaymentStatus())) {
                if (paymentId.equals(appointment.getPaymentId())) {
                    log.info(
                            "Duplicate payment.captured ignored: appointmentId={}",
                            appointment.getAppointmentId());
                } else {
                    log.warn(
                            "Conflicting payment.captured ignored for already-paid appointment: appointmentId={}",
                            appointment.getAppointmentId());
                }
                return;
            }

            appointmentService.markPaymentSuccessful(razorpayOrderId, paymentId);
            log.info(
                    "Razorpay payment.captured finalized: appointmentId={}",
                    appointment.getAppointmentId());

        } else if ("payment.failed".equals(event)) {
            JSONObject paymentObject;
            try {
                paymentObject = webhook
                        .getJSONObject("payload")
                        .getJSONObject("payment")
                        .getJSONObject("entity");
            } catch (JSONException ex) {
                throw new IllegalArgumentException("Malformed webhook payload structure.");
            }

            String paymentId = paymentObject.optString("id", "").trim();
            String razorpayOrderId = paymentObject.optString("order_id", "").trim();
            if (razorpayOrderId.isBlank()) {
                return;
            }

            TransactionTemplate tx = new TransactionTemplate(transactionManager);
            tx.executeWithoutResult(txStatus ->
                    appointmentRepository.findByRazorpayOrderIdForUpdate(razorpayOrderId).ifPresent(appointment -> {
                        // Never overwrite SUCCESS/PAID/NOT_REQUIRED or CANCELLED with a late failure event.
                        String currentPayment = appointment.getPaymentStatus();
                        if ("SUCCESS".equalsIgnoreCase(currentPayment)
                                || "PAID".equalsIgnoreCase(currentPayment)
                                || "NOT_REQUIRED".equalsIgnoreCase(currentPayment)
                                || "CANCELLED".equalsIgnoreCase(appointment.getStatus())) {
                            log.info(
                                    "Ignoring out-of-order payment.failed: appointmentId={}",
                                    appointment.getAppointmentId());
                            return;
                        }
                        if (!"FAILED".equalsIgnoreCase(currentPayment)) {
                            appointment.setPaymentStatus("FAILED");
                            if (!paymentId.isBlank()) {
                                appointment.setPaymentId(paymentId);
                            }
                            appointmentRepository.save(appointment);
                            log.info(
                                    "Razorpay payment.failed recorded: appointmentId={}",
                                    appointment.getAppointmentId());
                        }
                    }));
        } else {
            // Explicitly ignore order.created and other non-capture events.
            log.info("Ignoring unsupported Razorpay event: event={}", event);
        }
    }
}