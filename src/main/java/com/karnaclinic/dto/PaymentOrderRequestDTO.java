package com.karnaclinic.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.Size;
import lombok.Data;

/**
 * Request payload sent by the frontend to initiate a Razorpay payment order via
 * {@code POST /api/payment/create-order}.
 *
 * <p>The backend derives the authoritative consultation fee exclusively from the
 * validated {@code Doctor} entity on the server; optional {@code amount} is accepted
 * only as a mismatch-detection assertion (never trusted).</p>
 */
@Data
public class PaymentOrderRequestDTO {

    @Positive(message = "Amount must be positive.")
    private Integer amount;

    @Size(max = 120, message = "Customer name is too long.")
    private String customerName;

    @Size(max = 254, message = "Customer email is too long.")
    private String customerEmail;

    @Size(max = 20, message = "Customer phone is too long.")
    private String customerPhone;

    @NotBlank(message = "Appointment ID is required.")
    @Size(max = 64, message = "Appointment ID is too long.")
    private String appointmentId;
}