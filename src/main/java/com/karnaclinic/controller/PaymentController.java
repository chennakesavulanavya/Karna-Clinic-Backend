package com.karnaclinic.controller;

import org.springframework.web.bind.annotation.*;

import com.karnaclinic.dto.PaymentOrderRequestDTO;
import com.karnaclinic.dto.PaymentOrderResponseDTO;
import com.karnaclinic.service.RazorpayService;
import org.springframework.http.ResponseEntity;

import com.karnaclinic.dto.PaymentVerifyDTO;

import lombok.RequiredArgsConstructor;

@RestController
@RequestMapping("/api/payment")
@RequiredArgsConstructor
@CrossOrigin(origins = "*")
public class PaymentController {

    private final RazorpayService razorpayService;

    @PostMapping("/create-order")
    public PaymentOrderResponseDTO createOrder(
            @RequestBody PaymentOrderRequestDTO request) {

        return razorpayService.createOrder(

                request.getAmount());

    }
    
    @PostMapping("/verify")
    public ResponseEntity<?> verifyPayment(

            @RequestBody PaymentVerifyDTO request) {

        boolean verified = razorpayService.verifyPayment(

                request.getRazorpayOrderId(),

                request.getRazorpayPaymentId(),

                request.getRazorpaySignature());

        if (verified) {

            return ResponseEntity.ok().body("PAYMENT_VERIFIED");

        }

        return ResponseEntity
                .badRequest()
                .body("PAYMENT_VERIFICATION_FAILED");

    }

}