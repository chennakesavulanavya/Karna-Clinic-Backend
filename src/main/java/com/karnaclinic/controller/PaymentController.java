package com.karnaclinic.controller;

import org.springframework.web.bind.annotation.*;

import com.karnaclinic.dto.PaymentOrderRequestDTO;
import com.karnaclinic.dto.PaymentOrderResponseDTO;
import com.karnaclinic.service.RazorpayService;

import org.springframework.http.ResponseEntity;

import com.karnaclinic.dto.PaymentVerifyDTO;

import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;

@RestController
@RequestMapping("/api/payment")
@RequiredArgsConstructor
public class PaymentController {

    private final RazorpayService razorpayService;

    /**
     * Create Razorpay Order
     */
    @PostMapping("/create-order")
    public PaymentOrderResponseDTO createOrder(
            @RequestBody PaymentOrderRequestDTO request) {

        return razorpayService.createOrder(request);
    }

    /**
     * Verify Razorpay Payment Signature
     */
    @PostMapping("/verify")
    public ResponseEntity<?> verifyPayment(
            @RequestBody PaymentVerifyDTO request) {

        boolean verified = razorpayService.verifyPayment(
                request.getRazorpayOrderId(),
                request.getRazorpayPaymentId(),
                request.getRazorpaySignature()
        );

        if (verified) {

            return ResponseEntity.ok()
                    .body("PAYMENT_VERIFIED");
        }

        return ResponseEntity
                .badRequest()
                .body("PAYMENT_VERIFICATION_FAILED");
    }
    
    @PostMapping("/webhook")
    public ResponseEntity<String> razorpayWebhook(
            @RequestBody String payload,
            @RequestHeader(value = "X-Razorpay-Signature", required = false)
            String signature) {

        System.out.println("========== RAZORPAY WEBHOOK RECEIVED ==========");

        if (signature == null || signature.isBlank()) {
            System.out.println("Webhook rejected: missing signature.");
            return ResponseEntity
                    .status(HttpStatus.BAD_REQUEST)
                    .body("Missing webhook signature");
        }

        boolean validSignature =
                razorpayService.verifyWebhookSignature(
                        payload,
                        signature
                );

        if (!validSignature) {
            System.out.println("Webhook rejected: invalid signature.");
            return ResponseEntity
                    .status(HttpStatus.BAD_REQUEST)
                    .body("Invalid webhook signature");
        }

        System.out.println("Webhook signature verified successfully.");
        System.out.println("Webhook payload: " + payload);
        
        razorpayService.processWebhook(payload);

        return ResponseEntity.ok("WEBHOOK_RECEIVED");
    }
}