package com.karnaclinic.dto;

import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

@Data
@NoArgsConstructor
@AllArgsConstructor
public class PaymentOrderResponseDTO {

    private String orderId;

    private Integer amount;

    private String currency;

    private String razorpayKey;

}