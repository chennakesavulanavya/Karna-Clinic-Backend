package com.karnaclinic.service;

import org.json.JSONObject;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import com.karnaclinic.dto.PaymentOrderRequestDTO;
import com.karnaclinic.dto.PaymentOrderResponseDTO;
import com.karnaclinic.entity.Appointment;
import com.karnaclinic.repository.AppointmentRepository;
import com.razorpay.Order;
import com.razorpay.RazorpayClient;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

@Service
public class RazorpayService {

    @Value("${razorpay.key.id}")
    private String keyId;

    @Value("${razorpay.key.secret}")
    private String keySecret;
    
    @Value("${razorpay.webhook.secret}")
    private String webhookSecret;

    private final AppointmentRepository appointmentRepository;
    
    private final AppointmentService appointmentService;

    public RazorpayService(AppointmentRepository appointmentRepository,
    		AppointmentService appointmentService) {
        this.appointmentRepository = appointmentRepository;
        this.appointmentService = appointmentService;    
        }

    /**
     * Create Razorpay Order and associate it with the appointment.
     */
    public PaymentOrderResponseDTO createOrder(PaymentOrderRequestDTO request) {

        try {

            if (request.getAppointmentId() == null
                    || request.getAppointmentId().isBlank()) {

                throw new IllegalArgumentException(
                        "Appointment ID is required to create Razorpay order."
                );
            }

            if (request.getAmount() == null || request.getAmount() <= 0) {

                throw new IllegalArgumentException(
                        "Payment amount must be greater than zero."
                );
            }

            /*
             * Find the existing appointment.
             */
            Appointment appointment = appointmentRepository
                    .findByAppointmentId(request.getAppointmentId())
                    .orElseThrow(() ->
                            new RuntimeException(
                                    "Appointment not found: "
                                            + request.getAppointmentId()
                            )
                    );

            /*
             * Create Razorpay client.
             */
            RazorpayClient razorpay =
                    new RazorpayClient(keyId, keySecret);

            /*
             * Create Razorpay order.
             */
            JSONObject options = new JSONObject();

            options.put(
                    "amount",
                    request.getAmount() * 100
            );

            options.put(
                    "currency",
                    "INR"
            );

            /*
             * Use our Karna Clinic appointment ID
             * as the Razorpay receipt.
             */
            options.put(
                    "receipt",
                    request.getAppointmentId()
            );

            options.put(
                    "payment_capture",
                    1
            );

            Order order =
                    razorpay.orders.create(options);

            /*
             * Get Razorpay Order ID.
             */
            String razorpayOrderId =
                    order.get("id");

            /*
             * Save Razorpay Order ID against
             * the Karna Clinic appointment.
             */
            appointment.setRazorpayOrderId(
                    razorpayOrderId
            );

            appointmentRepository.save(appointment);

            System.out.println(
                    "Razorpay Order Created: "
                            + razorpayOrderId
            );

            System.out.println(
                    "Appointment ID: "
                            + appointment.getAppointmentId()
            );

            /*
             * Return order details to frontend.
             */
            return new PaymentOrderResponseDTO(
                    razorpayOrderId,
                    request.getAmount(),
                    "INR",
                    keyId
            );

        } catch (Exception ex) {

            ex.printStackTrace();

            throw new RuntimeException(
                    "Unable to create Razorpay order: "
                            + ex.getMessage()
            );
        }
    }

    /**
     * Verify Razorpay Payment Signature.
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

            e.printStackTrace();

            return false;
        }
    }
    
    public boolean verifyWebhookSignature(
            String payload,
            String razorpaySignature) {

        try {
            Mac mac = Mac.getInstance("HmacSHA256");

            SecretKeySpec secretKeySpec = new SecretKeySpec(
                    webhookSecret.getBytes(StandardCharsets.UTF_8),
                    "HmacSHA256"
            );

            mac.init(secretKeySpec);

            byte[] hash = mac.doFinal(
                    payload.getBytes(StandardCharsets.UTF_8)
            );

            StringBuilder generatedSignature = new StringBuilder();

            for (byte b : hash) {
                generatedSignature.append(
                        String.format("%02x", b)
                );
            }

            return MessageDigest.isEqual(
                    generatedSignature.toString()
                            .getBytes(StandardCharsets.UTF_8),
                    razorpaySignature.getBytes(StandardCharsets.UTF_8)
            );

        } catch (Exception e) {
            e.printStackTrace();
            return false;
        }
    }
    
    public void processWebhook(String payload) {

        try {
            JSONObject webhook = new JSONObject(payload);

            String event = webhook.optString("event", "");

            System.out.println("Razorpay Webhook Event: " + event);

            /*
             * We only process payment.captured at this stage.
             */
            if ("payment.captured".equals(event)) {

                JSONObject payloadObject =
                        webhook.getJSONObject("payload");

                JSONObject paymentObject =
                        payloadObject
                                .getJSONObject("payment")
                                .getJSONObject("entity");

                String paymentId =
                        paymentObject.optString("id", null);

                String razorpayOrderId =
                        paymentObject.optString("order_id", null);

                long razorpayAmount =
                        paymentObject.optLong("amount", -1);

                System.out.println(
                        "Payment ID: " + paymentId
                );

                System.out.println(
                        "Razorpay Order ID: " + razorpayOrderId
                );

                System.out.println(
                        "Razorpay Amount: " + razorpayAmount
                );

                /*
                 * Basic validation
                 */
                if (paymentId == null || paymentId.isBlank()) {
                    throw new RuntimeException(
                            "Webhook payment ID is missing."
                    );
                }

                if (razorpayOrderId == null
                        || razorpayOrderId.isBlank()) {

                    throw new RuntimeException(
                            "Webhook Razorpay order ID is missing."
                    );
                }

                if (razorpayAmount <= 0) {
                    throw new RuntimeException(
                            "Webhook payment amount is invalid."
                    );
                }

                /*
                 * Find our appointment using the Razorpay order ID.
                 */
                Appointment appointment =
                        appointmentRepository
                                .findByRazorpayOrderId(
                                        razorpayOrderId
                                )
                                .orElseThrow(() ->
                                        new RuntimeException(
                                                "Appointment not found for Razorpay order: "
                                                        + razorpayOrderId
                                        )
                                );

                /*
                 * Verify the amount.
                 *
                 * Database stores ₹350.
                 * Razorpay sends amount in paise.
                 *
                 * ₹350 = 35000 paise.
                 */
                long expectedAmount =
                        appointment.getPaymentAmount() * 100L;

                if (razorpayAmount != expectedAmount) {

                    throw new RuntimeException(
                            "Payment amount mismatch. Expected: "
                                    + expectedAmount
                                    + " but received: "
                                    + razorpayAmount
                    );
                }

                /*
                 * Idempotency:
                 * If this payment was already processed,
                 * don't process it again.
                 */
                if ("SUCCESS".equalsIgnoreCase(
                        appointment.getPaymentStatus())
                        && paymentId.equals(
                        appointment.getPaymentId())) {

                    System.out.println(
                            "Payment already processed: "
                                    + paymentId
                    );

                    return;
                }

                /*
                 * Mark appointment as paid.
                 */
                appointmentService.markPaymentSuccessful(
                        razorpayOrderId,
                        paymentId
                );

                System.out.println(
                        "Payment successfully recorded for appointment: "
                                + appointment.getAppointmentId()
                );

            } else if ("payment.failed".equals(event)) {

                /*
                 * Handle failed payment.
                 */
                JSONObject payloadObject =
                        webhook.getJSONObject("payload");

                JSONObject paymentObject =
                        payloadObject
                                .getJSONObject("payment")
                                .getJSONObject("entity");

                String paymentId =
                        paymentObject.optString("id", null);

                String razorpayOrderId =
                        paymentObject.optString("order_id", null);

                System.out.println(
                        "Payment failed. Payment ID: "
                                + paymentId
                );

                System.out.println(
                        "Payment failed. Order ID: "
                                + razorpayOrderId
                );

                if (razorpayOrderId != null
                        && !razorpayOrderId.isBlank()) {

                    appointmentRepository
                            .findByRazorpayOrderId(
                                    razorpayOrderId
                            )
                            .ifPresent(appointment -> {

                                /*
                                 * Don't overwrite a successful payment
                                 * with a failed event.
                                 */
                                if (!"SUCCESS".equalsIgnoreCase(
                                        appointment.getPaymentStatus())) {

                                    appointment.setPaymentStatus(
                                            "FAILED"
                                    );

                                    appointment.setPaymentId(
                                            paymentId
                                    );

                                    appointmentRepository.save(
                                            appointment
                                    );

                                    System.out.println(
                                            "Appointment marked as payment FAILED: "
                                                    + appointment.getAppointmentId()
                                    );
                                }
                            });
                }
            } else {

                /*
                 * Ignore other webhook events for now.
                 */
                System.out.println(
                        "Ignoring unsupported Razorpay event: "
                                + event
                );
            }

        } catch (Exception e) {

            System.err.println(
                    "Razorpay webhook processing failed."
            );

            e.printStackTrace();

            throw new RuntimeException(
                    "Webhook processing failed: "
                            + e.getMessage(),
                    e
            );
        }
    }
}