package com.karnaclinic.dto;

import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * Request payload carrying Razorpay Checkout completion fields for server-side HMAC
 * signature verification.
 *
 * <p>Architectural role: Supplies {@code razorpayOrderId}, {@code razorpayPaymentId}, and
 * {@code razorpaySignature} to {@code PaymentController} so the backend can recompute the
 * HMAC-SHA256 digest using its secret key and confirm authenticity. Note that no Jakarta
 * Validation annotations are currently declared on these fields.</p>
 */
@Data
@NoArgsConstructor
@AllArgsConstructor
public class PaymentVerifyDTO {

    private String razorpayOrderId;

    private String razorpayPaymentId;

    private String razorpaySignature;

    /** Optional booking reference used to cross-check order-to-appointment association. */
    private String appointmentId;

}