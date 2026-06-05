package com.karnaclinic.controller;

import com.karnaclinic.dto.PaymentOrderRequestDTO;
import com.karnaclinic.dto.PaymentOrderResponseDTO;
import com.karnaclinic.service.RazorpayService;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.*;
import com.karnaclinic.dto.PaymentVerifyDTO;

@RestController
@RequestMapping("/api/payment")
@RequiredArgsConstructor
@CrossOrigin
public class PaymentController {

    private final RazorpayService razorpayService;

    @PostMapping("/create-order")
    public PaymentOrderResponseDTO createOrder(
            @RequestBody PaymentOrderRequestDTO request
    ) throws Exception {

        return razorpayService.createOrder(
                request.getAmount()
        );
    }
    
    @PostMapping("/verify")
    public boolean verifyPayment(
            @RequestBody PaymentVerifyDTO request
    ) throws Exception {

        return razorpayService.verifyPayment(
                request.getRazorpayOrderId(),
                request.getRazorpayPaymentId(),
                request.getRazorpaySignature()
        );
    }
}