package com.karnaclinic.dto;

import lombok.Data;

@Data
public class PaymentOrderRequestDTO {

    private Integer amount;

    private String customerName;

    private String customerEmail;

    private String customerPhone;
    
    private String appointmentId;
}