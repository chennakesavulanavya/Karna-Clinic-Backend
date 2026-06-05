package com.karnaclinic.dto;

import lombok.AllArgsConstructor;
import lombok.Data;

@Data
@AllArgsConstructor
public class PaymentOrderResponseDTO {

    private String orderId;
    private Integer amount;
    private String currency;

}