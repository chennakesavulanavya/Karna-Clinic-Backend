package com.karnaclinic.service;

import com.karnaclinic.dto.PaymentOrderResponseDTO;
import com.razorpay.*;
import lombok.RequiredArgsConstructor;
import org.json.JSONObject;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import com.razorpay.Utils;


@Service
@RequiredArgsConstructor
public class RazorpayService {

    @Value("${razorpay.key.id}")
    private String keyId;

    @Value("${razorpay.key.secret}")
    private String keySecret;

    public PaymentOrderResponseDTO createOrder(Integer amount) throws Exception {

        RazorpayClient client =
                new RazorpayClient(keyId, keySecret);

        JSONObject orderRequest = new JSONObject();

        orderRequest.put("amount", amount * 100);

        orderRequest.put("currency", "INR");

        orderRequest.put("receipt",
                "karna_" + System.currentTimeMillis());

        Order order = client.orders.create(orderRequest);

        return new PaymentOrderResponseDTO(
                order.get("id"),
                amount,
                "INR"
        );
    }
    
    public boolean verifyPayment(
            String orderId,
            String paymentId,
            String signature
    ) throws Exception {

        JSONObject options = new JSONObject();

        options.put("razorpay_order_id", orderId);

        options.put("razorpay_payment_id", paymentId);

        options.put("razorpay_signature", signature);

        return Utils.verifyPaymentSignature(
                options,
                keySecret
        );
    }
}