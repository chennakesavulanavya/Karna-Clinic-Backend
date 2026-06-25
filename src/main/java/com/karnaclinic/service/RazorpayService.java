package com.karnaclinic.service;

import org.json.JSONObject;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import com.karnaclinic.dto.PaymentOrderResponseDTO;
import com.razorpay.Order;
import com.razorpay.RazorpayClient;

@Service
public class RazorpayService {

    @Value("${razorpay.key.id}")
    private String keyId;

    @Value("${razorpay.key.secret}")
    private String keySecret;

    public PaymentOrderResponseDTO createOrder(Integer amount) {

        try {

            RazorpayClient razorpay =
                    new RazorpayClient(keyId, keySecret);

            JSONObject options = new JSONObject();

            options.put("amount", amount * 100);

            options.put("currency", "INR");

            options.put("receipt",
                    "KC-" + System.currentTimeMillis());

            options.put("payment_capture", 1);

            Order order =
                    razorpay.orders.create(options);

            return new PaymentOrderResponseDTO(

                    order.get("id"),

                    amount,

                    "INR",

                    keyId);

        } catch (Exception ex) {

            throw new RuntimeException(ex.getMessage());

        }

    }
    
    public boolean verifyPayment(

            String razorpayOrderId,

            String razorpayPaymentId,

            String razorpaySignature) {

        try {

            JSONObject attributes = new JSONObject();

            attributes.put("razorpay_order_id", razorpayOrderId);

            attributes.put("razorpay_payment_id", razorpayPaymentId);

            attributes.put("razorpay_signature", razorpaySignature);

            return com.razorpay.Utils.verifyPaymentSignature(
                    attributes,
                    keySecret);

        } catch (Exception e) {

            return false;

        }

    }

}