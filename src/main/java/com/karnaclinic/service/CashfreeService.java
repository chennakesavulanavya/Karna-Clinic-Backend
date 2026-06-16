package com.karnaclinic.service;

import com.karnaclinic.dto.CashfreeOrderResponseDTO;
import lombok.RequiredArgsConstructor;
import org.json.JSONObject;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.*;
import org.springframework.stereotype.Service;
import org.springframework.web.client.RestTemplate;

import java.util.UUID;

@Service
@RequiredArgsConstructor
public class CashfreeService {

    @Value("${cashfree.client.id}")
    private String clientId;

    @Value("${cashfree.client.secret}")
    private String clientSecret;

    @Value("${cashfree.environment}")
    private String environment;

    public CashfreeOrderResponseDTO createOrder(
            Integer amount,
            String customerName,
            String customerEmail,
            String customerPhone
    ) {

        try {

            String orderId =
                    "KC-" + UUID.randomUUID();

            JSONObject customerDetails =
                    new JSONObject();

            customerDetails.put(
                    "customer_id",
                    customerPhone
            );

            customerDetails.put(
                    "customer_name",
                    customerName
            );

            customerDetails.put(
                    "customer_email",
                    customerEmail
            );

            customerDetails.put(
                    "customer_phone",
                    customerPhone
            );

            JSONObject request =
                    new JSONObject();

            request.put("order_id", orderId);

            request.put("order_amount", amount);

            request.put("order_currency", "INR");

            request.put(
                    "customer_details",
                    customerDetails
            );

            HttpHeaders headers =
                    new HttpHeaders();

            headers.setContentType(
                    MediaType.APPLICATION_JSON
            );

            headers.set(
                    "x-client-id",
                    clientId
            );

            headers.set(
                    "x-client-secret",
                    clientSecret
            );

            headers.set(
                    "x-api-version",
                    "2023-08-01"
            );

            HttpEntity<String> entity =
                    new HttpEntity<>(
                            request.toString(),
                            headers
                    );

            RestTemplate restTemplate =
                    new RestTemplate();

            String url =
                    "https://sandbox.cashfree.com/pg/orders";

            ResponseEntity<String> response =
                    restTemplate.exchange(
                            url,
                            HttpMethod.POST,
                            entity,
                            String.class
                    );

            JSONObject responseJson =
                    new JSONObject(
                            response.getBody()
                    );

            return new CashfreeOrderResponseDTO(
                    responseJson.getString(
                            "payment_session_id"
                    ),
                    responseJson.getString(
                            "order_id"
                    )
            );

        } catch (Exception e) {

            throw new RuntimeException(
                    "Cashfree Order Creation Failed",
                    e
            );
        }
    }
    
    public String getPaymentStatus(String orderId) {

        try {

            HttpHeaders headers = new HttpHeaders();

            headers.set(
                    "x-client-id",
                    clientId
            );

            headers.set(
                    "x-client-secret",
                    clientSecret
            );

            headers.set(
                    "x-api-version",
                    "2023-08-01"
            );

            HttpEntity<String> entity =
                    new HttpEntity<>(headers);

            RestTemplate restTemplate =
                    new RestTemplate();

            ResponseEntity<String> response =
                    restTemplate.exchange(
                            "https://sandbox.cashfree.com/pg/orders/" + orderId,
                            HttpMethod.GET,
                            entity,
                            String.class
                    );

            JSONObject json =
                    new JSONObject(
                            response.getBody()
                    );

            return json.getString("order_status");

        } catch (Exception e) {

            throw new RuntimeException(
                    "Unable to verify payment",
                    e
            );
        }
    }
}