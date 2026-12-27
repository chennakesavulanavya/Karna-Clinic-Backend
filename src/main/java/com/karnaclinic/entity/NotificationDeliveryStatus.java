package com.karnaclinic.entity;

/**
 * Standardized delivery state constants for independent meeting-link notification
 * channels (Brevo email and Meta WhatsApp Cloud API).
 *
 * <p><b>Why separate from {@link MeetingStatus} (P23-HIGH-04):</b> A provisioned
 * Google Meet room must stay {@code READY} even when an email or WhatsApp provider
 * rejects a message. Tracking delivery status independently per channel ensures one
 * failing provider never masks the other, retries are bounded with exponential backoff,
 * and exhausted jobs move cleanly to {@link #FAILED_PERMANENT} instead of looping
 * indefinitely.</p>
 */
public final class NotificationDeliveryStatus {

    /** Awaiting first delivery attempt once the meeting link is {@code READY}. */
    public static final String PENDING = "PENDING";

    /**
     * Transient worker lease acquired before invoking the external provider outside the
     * database lock. The channel's {@code *_notify_next_attempt_at} stores the lease
     * expiry timestamp so a crashed JVM recovers automatically on restart.
     */
    public static final String IN_PROGRESS = "IN_PROGRESS";

    /** Provider accepted the notification (HTTP 2xx); never retried automatically. */
    public static final String SENT = "SENT";

    /** Delivery intentionally skipped (for example, appointment cancelled before send). */
    public static final String SKIPPED = "SKIPPED";

    /** Transient delivery failure eligible for retry once {@code *_notify_next_attempt_at} passes. */
    public static final String FAILED = "FAILED";

    /** Terminal exhaustion state after reaching max attempts; never polled again automatically. */
    public static final String FAILED_PERMANENT = "FAILED_PERMANENT";

    private NotificationDeliveryStatus() {
    }
}
