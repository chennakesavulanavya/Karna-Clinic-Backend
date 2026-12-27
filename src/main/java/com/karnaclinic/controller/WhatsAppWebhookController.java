package com.karnaclinic.controller;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;

/**
 * REST controller integrating Meta's WhatsApp Cloud API webhooks under {@code /api/whatsapp}.
 *
 * <p><b>Security hardening (P23-HIGH-02):</b></p>
 * <ul>
 *   <li>{@code GET /webhook} performs Meta subscription verification using
 *       {@code whatsapp.webhook.verify.token} with constant-time comparison and never logs
 *       received token values.</li>
 *   <li>{@code POST /webhook} validates {@code X-Hub-Signature-256} using HMAC-SHA256
 *       keyed strictly with the Meta App Secret ({@code WHATSAPP_APP_SECRET} — NEVER the
 *       verify token) over the exact raw request bytes BEFORE parsing JSON.</li>
 *   <li>Missing, malformed, or invalid signatures (or unset app secret) fail closed with
 *       HTTP {@code 401}. Raw payloads, phone numbers, and message IDs are never logged.</li>
 * </ul>
 */
@RestController
@RequestMapping("/api/whatsapp")
public class WhatsAppWebhookController {

    private static final Logger log = LoggerFactory.getLogger(WhatsAppWebhookController.class);
    private static final String SIGNATURE_PREFIX = "sha256=";
    private static final int EXPECTED_HEADER_LENGTH = SIGNATURE_PREFIX.length() + 64;
    static final int MAX_WEBHOOK_BODY_BYTES = 1_048_576; // 1 MB hard cap (P26BR-MED-02)

    private final String verifyToken;
    private final String appSecret;
    private final ObjectMapper objectMapper;

    public WhatsAppWebhookController(
            @Value("${whatsapp.webhook.verify.token:}") String verifyToken,
            @Value("${WHATSAPP_APP_SECRET:}") String appSecret,
            ObjectMapper objectMapper) {
        this.verifyToken = verifyToken;
        this.appSecret = appSecret;
        this.objectMapper = objectMapper;
    }

    /**
     * Meta GET subscription verification handshake (separate from POST HMAC validation).
     */
    @GetMapping("/webhook")
    public ResponseEntity<String> verifyWebhook(
            @RequestParam(name = "hub.mode", required = false) String mode,
            @RequestParam(name = "hub.verify_token", required = false) String token,
            @RequestParam(name = "hub.challenge", required = false) String challenge) {

        if (verifyToken == null || verifyToken.isBlank()
                || token == null || token.isBlank()
                || !"subscribe".equals(mode)) {
            log.warn("WhatsApp webhook verification rejected.");
            return ResponseEntity.status(HttpStatus.FORBIDDEN).body("Forbidden");
        }

        boolean matches = MessageDigest.isEqual(
                verifyToken.getBytes(StandardCharsets.UTF_8),
                token.getBytes(StandardCharsets.UTF_8));
        if (matches) {
            log.info("WhatsApp webhook verification succeeded.");
            return ResponseEntity.ok()
                    .contentType(MediaType.TEXT_PLAIN)
                    .body(challenge != null ? challenge : "");
        }

        log.warn("WhatsApp webhook verification rejected.");
        return ResponseEntity.status(HttpStatus.FORBIDDEN).body("Forbidden");
    }

    /**
     * Receives Meta WhatsApp Cloud API POST webhook events. Verifies
     * {@code X-Hub-Signature-256} over exact raw bytes BEFORE parsing JSON.
     */
    @PostMapping("/webhook")
    public ResponseEntity<String> receiveWebhook(
            @RequestBody(required = false) byte[] rawBody,
            @RequestHeader(value = "X-Hub-Signature-256", required = false) String signatureHeader) {

        if (rawBody == null || rawBody.length == 0) {
            log.warn("WhatsApp webhook rejected: empty body.");
            return ResponseEntity.status(HttpStatus.BAD_REQUEST).body("Empty webhook body");
        }
        if (rawBody.length > MAX_WEBHOOK_BODY_BYTES) {
            log.warn("WhatsApp webhook rejected: payload too large.");
            return ResponseEntity.status(HttpStatus.PAYLOAD_TOO_LARGE).body("Webhook payload exceeds limit");
        }

        if (!verifyMetaSignature(rawBody, signatureHeader)) {
            log.warn("WhatsApp webhook rejected: invalid or missing signature.");
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED).body("Invalid webhook signature");
        }

        Map<String, Object> payload;
        try {
            payload = objectMapper.readValue(rawBody, new TypeReference<Map<String, Object>>() {});
        } catch (Exception ex) {
            log.warn("WhatsApp webhook rejected: malformed JSON payload.");
            return ResponseEntity.status(HttpStatus.BAD_REQUEST).body("Invalid JSON payload");
        }

        processWebhookSanitized(payload);
        return ResponseEntity.ok("EVENT_RECEIVED");
    }

    /**
     * Validates {@code X-Hub-Signature-256: sha256=<64 hex chars>} using constant-time
     * HMAC-SHA256 comparison keyed strictly with {@code WHATSAPP_APP_SECRET}.
     */
    public boolean verifyMetaSignature(byte[] rawBody, String signatureHeader) {
        if (appSecret == null || appSecret.isBlank()
                || rawBody == null || rawBody.length == 0
                || signatureHeader == null) {
            return false;
        }
        String trimmed = signatureHeader.trim();
        if (trimmed.length() != EXPECTED_HEADER_LENGTH
                || !trimmed.regionMatches(true, 0, SIGNATURE_PREFIX, 0, SIGNATURE_PREFIX.length())) {
            return false;
        }
        String hexPart = trimmed.substring(SIGNATURE_PREFIX.length()).toLowerCase(Locale.ENGLISH);
        if (!hexPart.matches("^[0-9a-f]{64}$")) {
            return false;
        }

        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(appSecret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            byte[] digest = mac.doFinal(rawBody);
            StringBuilder expectedHex = new StringBuilder(64);
            for (byte b : digest) {
                expectedHex.append(String.format("%02x", b));
            }
            return MessageDigest.isEqual(
                    expectedHex.toString().getBytes(StandardCharsets.UTF_8),
                    hexPart.getBytes(StandardCharsets.UTF_8));
        } catch (Exception ex) {
            return false;
        }
    }

    /**
     * Processes webhook events while logging strictly aggregate counts — never raw
     * payloads, phone numbers, message bodies, or recipient identifiers.
     */
    private void processWebhookSanitized(Map<String, Object> payload) {
        int statusCount = 0;
        int failedCount = 0;
        int messageCount = 0;

        try {
            Object entryObj = payload != null ? payload.get("entry") : null;
            if (entryObj instanceof List<?> entries) {
                for (Object entryItem : entries) {
                    if (!(entryItem instanceof Map<?, ?> entryMap)) {
                        continue;
                    }
                    Object changesObj = entryMap.get("changes");
                    if (!(changesObj instanceof List<?> changes)) {
                        continue;
                    }
                    for (Object changeItem : changes) {
                        if (!(changeItem instanceof Map<?, ?> changeMap)) {
                            continue;
                        }
                        Object valueObj = changeMap.get("value");
                        if (!(valueObj instanceof Map<?, ?> valueMap)) {
                            continue;
                        }
                        if (valueMap.get("statuses") instanceof List<?> statuses) {
                            statusCount += statuses.size();
                            for (Object statusItem : statuses) {
                                if (statusItem instanceof Map<?, ?> statusMap
                                        && "failed".equals(statusMap.get("status"))) {
                                    failedCount++;
                                }
                            }
                        }
                        if (valueMap.get("messages") instanceof List<?> messages) {
                            messageCount += messages.size();
                        }
                    }
                }
            }
            log.info(
                    "WhatsApp webhook processed: statuses={}, failedStatuses={}, incomingMessages={}",
                    statusCount,
                    failedCount,
                    messageCount);
        } catch (Exception ex) {
            log.error("WhatsApp webhook processing error: errorType={}", ex.getClass().getSimpleName());
        }
    }
}
