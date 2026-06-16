package com.karnaclinic.dto;

import lombok.AllArgsConstructor;
import lombok.Data;

@Data
@AllArgsConstructor
public class CashfreeOrderResponseDTO {

    private String paymentSessionId;

    private String orderId;

}