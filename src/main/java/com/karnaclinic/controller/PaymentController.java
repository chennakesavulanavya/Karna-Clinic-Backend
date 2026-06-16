package com.karnaclinic.controller;

import com.karnaclinic.dto.PaymentOrderRequestDTO;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.*;
import com.karnaclinic.service.CashfreeService;
import com.karnaclinic.dto.CashfreeOrderResponseDTO;
import com.karnaclinic.dto.CashfreePaymentStatusDTO;;

@RestController
@RequestMapping("/api/payment")
@RequiredArgsConstructor
@CrossOrigin
public class PaymentController {

    private final CashfreeService cashfreeService;
    
    @PostMapping("/cashfree/create-order")
    public CashfreeOrderResponseDTO createCashfreeOrder(
            @RequestBody PaymentOrderRequestDTO request
    ) {

        return cashfreeService.createOrder(
                request.getAmount(),
                request.getCustomerName(),
                request.getCustomerEmail(),
                request.getCustomerPhone()
        );
    }
    
    @GetMapping("/cashfree/status/{orderId}")
    public CashfreePaymentStatusDTO getStatus(
            @PathVariable String orderId
    ) {

        return new CashfreePaymentStatusDTO(
                cashfreeService.getPaymentStatus(orderId)
        );
    }
}