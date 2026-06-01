package com.karnaclinic.service;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.mail.SimpleMailMessage;
import org.springframework.mail.javamail.JavaMailSender;
import org.springframework.stereotype.Service;

import com.karnaclinic.entity.Appointment;

import lombok.RequiredArgsConstructor;

@Service
@RequiredArgsConstructor
public class EmailService {

    private final JavaMailSender mailSender;

    @Value("${spring.mail.username}")
    private String senderEmail;

    public void sendAppointmentConfirmation(
            Appointment appointment
    ) {

        SimpleMailMessage message =
                new SimpleMailMessage();

        message.setFrom(senderEmail);

        message.setTo(
                appointment.getEmail()
        );

        message.setSubject(
                "Appointment Confirmed - Karna Clinic"
        );

        String body =
                "Hello "
                + appointment.getFullName()
                + ",\n\n"

                + "Your appointment is confirmed.\n\n"

                + "Appointment ID : "
                + appointment.getAppointmentId()
                + "\n"

                + "Date : "
                + appointment.getAppointmentDate()
                + "\n"

                + "Time : "
                + appointment.getSlot()
                + "\n"

                + "Payment : ₹"
                + appointment.getPaymentAmount()
                + "\n\n"

                + "Doctor WhatsApp:\n"
                + "https://wa.me/918555866631\n\n"

                + "Thank you,\n"
                + "Karna Clinic";

        message.setText(body);

        mailSender.send(message);

        System.out.println(
            "Email sent successfully"
        );
    }
}