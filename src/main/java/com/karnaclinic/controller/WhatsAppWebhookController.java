package com.karnaclinic.controller;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.Map;

@RestController
@RequestMapping("/api/whatsapp")
public class WhatsAppWebhookController {

    @Value("${whatsapp.webhook.verify.token}")
    private String verifyToken;

    /**
     * Meta Webhook Verification
     *
     * Meta sends:
     * hub.mode
     * hub.verify_token
     * hub.challenge
     */
    @GetMapping("/webhook")
    public ResponseEntity<String> verifyWebhook(
            @RequestParam(name = "hub.mode", required = false) String mode,
            @RequestParam(name = "hub.verify_token", required = false) String token,
            @RequestParam(name = "hub.challenge", required = false) String challenge) {

        System.out.println("====================================");
        System.out.println("WhatsApp Webhook Verification Request");
        System.out.println("Mode      : " + mode);
        System.out.println("VerifyToken received : " + token);
        System.out.println("====================================");

        if ("subscribe".equals(mode) && verifyToken.equals(token)) {

            System.out.println("WhatsApp Webhook Verification Successful");

            return ResponseEntity.ok(challenge);
        }

        System.err.println("WhatsApp Webhook Verification Failed");

        return ResponseEntity.status(403).body("Forbidden");
    }

    /**
     * WhatsApp Webhook Events
     *
     * Receives:
     * - sent
     * - delivered
     * - read
     * - failed
     * - incoming messages
     */
    @PostMapping("/webhook")
    public ResponseEntity<String> receiveWebhook(
            @RequestBody Map<String, Object> payload) {

        System.out.println();
        System.out.println("====================================");
        System.out.println("WhatsApp Webhook Received");
        System.out.println("====================================");

        System.out.println("Payload:");
        System.out.println(payload);

        processWebhook(payload);

        System.out.println("====================================");
        System.out.println("WhatsApp Webhook Processing Complete");
        System.out.println("====================================");

        return ResponseEntity.ok("EVENT_RECEIVED");
    }

    @SuppressWarnings("unchecked")
    private void processWebhook(Map<String, Object> payload) {

        try {

            Object entryObject = payload.get("entry");

            if (!(entryObject instanceof List<?> entryList)) {
                return;
            }

            for (Object entryObjectItem : entryList) {

                if (!(entryObjectItem instanceof Map<?, ?> entryMap)) {
                    continue;
                }

                Object changesObject = entryMap.get("changes");

                if (!(changesObject instanceof List<?> changesList)) {
                    continue;
                }

                for (Object changeObject : changesList) {

                    if (!(changeObject instanceof Map<?, ?> changeMap)) {
                        continue;
                    }

                    Object valueObject = changeMap.get("value");

                    if (!(valueObject instanceof Map<?, ?> valueMap)) {
                        continue;
                    }

                    /*
                     * MESSAGE STATUS EVENTS
                     */
                    Object statusesObject = valueMap.get("statuses");

                    if (statusesObject instanceof List<?> statusesList) {

                        for (Object statusObject : statusesList) {

                            if (!(statusObject instanceof Map<?, ?> statusMap)) {
                                continue;
                            }

                            Object messageId =
                                    statusMap.get("id");

                            Object status =
                                    statusMap.get("status");

                            Object recipientId =
                                    statusMap.get("recipient_id");

                            Object timestamp =
                                    statusMap.get("timestamp");

                            System.out.println();
                            System.out.println("------------------------------------");
                            System.out.println("WhatsApp Message Status");
                            System.out.println("------------------------------------");
                            System.out.println("Message ID : " + messageId);
                            System.out.println("Recipient  : " + recipientId);
                            System.out.println("Status     : " + status);
                            System.out.println("Timestamp  : " + timestamp);

                            /*
                             * FAILED MESSAGE
                             */
                            if ("failed".equals(status)) {

                                Object errors =
                                        statusMap.get("errors");

                                System.err.println();
                                System.err.println("WhatsApp Message FAILED");
                                System.err.println("Message ID : " + messageId);
                                System.err.println("Recipient  : " + recipientId);
                                System.err.println("Errors     : " + errors);
                            }

                            System.out.println("------------------------------------");
                        }
                    }

                    /*
                     * INCOMING MESSAGE EVENTS
                     *
                     * We are only logging these for now.
                     * We are NOT replying automatically.
                     */
                    Object messagesObject =
                            valueMap.get("messages");

                    if (messagesObject instanceof List<?> messagesList) {

                        for (Object messageObject : messagesList) {

                            if (!(messageObject instanceof Map<?, ?> messageMap)) {
                                continue;
                            }

                            System.out.println();
                            System.out.println("------------------------------------");
                            System.out.println("Incoming WhatsApp Message");
                            System.out.println("------------------------------------");
                            System.out.println(
                                    "Message ID : "
                                            + messageMap.get("id")
                            );
                            System.out.println(
                                    "From       : "
                                            + messageMap.get("from")
                            );
                            System.out.println(
                                    "Type       : "
                                            + messageMap.get("type")
                            );
                            System.out.println("------------------------------------");
                        }
                    }
                }
            }

        } catch (Exception e) {

            System.err.println("Error processing WhatsApp webhook:");
            e.printStackTrace();
        }
    }
}