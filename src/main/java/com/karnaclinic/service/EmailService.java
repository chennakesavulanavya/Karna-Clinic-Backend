package com.karnaclinic.service;

import java.util.HashMap;
import java.util.Map;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Service;
import org.springframework.web.client.RestTemplate;

import com.karnaclinic.entity.Appointment;

@Service
public class EmailService {

    @Value("${BREVO_API_KEY}")
    private String brevoApiKey;

    public void sendAppointmentConfirmation(Appointment appointment) {

        try {

            RestTemplate restTemplate = new RestTemplate();

            HttpHeaders headers = new HttpHeaders();
            headers.setContentType(MediaType.APPLICATION_JSON);
            headers.set("api-key", brevoApiKey);

            Map<String, Object> requestBody = new HashMap<>();

            Map<String, String> sender = new HashMap<>();
            sender.put("name", "Karna Clinic");
            sender.put("email", "sravsvr2023@gmail.com");

            requestBody.put("sender", sender);

            requestBody.put(
                    "to",
                    new Object[] {
                            Map.of(
                                    "email", appointment.getEmail(),
                                    "name", appointment.getFullName())
                    });

            requestBody.put(
                    "subject",
                    "Appointment Confirmed - Karna Clinic");

            String htmlContent =
                    "<html><body>"
                            + "<h2>Appointment Confirmed</h2>"
                            + "<p>Hello <b>" + appointment.getFullName() + "</b>,</p>"
                            + "<p>Your appointment has been successfully confirmed.</p>"
                            + "<hr>"
                            + "<p><b>Appointment ID:</b> "
                            + appointment.getAppointmentId() + "</p>"

                            + "<p><b>Date:</b> "
                            + appointment.getAppointmentDate() + "</p>"

                            + "<p><b>Time:</b> "
                            + appointment.getSlot() + "</p>"

                            + "<p><b>Payment:</b> ₹"
                            + appointment.getPaymentAmount() + "</p>"

                            + "<p><b>Doctor WhatsApp:</b><br>"
                            + "<a href='https://wa.me/918555866631'>"
                            + "Contact Doctor"
                            + "</a></p>"

                            + "<br>"
                            + "<p>Thank you,<br><b>Karna Clinic</b></p>"
                            + "</body></html>";

            requestBody.put("htmlContent", htmlContent);

            HttpEntity<Map<String, Object>> entity =
                    new HttpEntity<>(requestBody, headers);

            ResponseEntity<String> response =
                    restTemplate.postForEntity(
                            "https://api.brevo.com/v3/smtp/email",
                            entity,
                            String.class);

            System.out.println("Brevo Email Sent: " + response.getBody());

        } catch (Exception e) {

            System.out.println("Brevo Email Failed");
            e.printStackTrace();
        }
    }
}