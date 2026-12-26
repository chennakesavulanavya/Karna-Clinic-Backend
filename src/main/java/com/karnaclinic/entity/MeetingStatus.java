package com.karnaclinic.entity;

/**
 * Standardized string constants for {@link Appointment#getMeetingStatus()} and
 * {@link Appointment#getMeetingProvider()} lifecycle transitions.
 *
 * <p>Stored as strings to stay compatible with existing PostgreSQL {@code varchar}
 * columns and partial index {@code ix_appointments_meeting_work}.</p>
 */
public final class MeetingStatus {

    public static final String PROVIDER_GOOGLE_MEET = "GOOGLE_MEET";

    /** Appointment is not yet paid (e.g., {@code PENDING_PAYMENT}) — no event should be created yet. */
    public static final String NOT_REQUIRED = "NOT_REQUIRED";

    /** Paid appointment awaiting Google Calendar event + Meet conference creation. */
    public static final String PENDING = "PENDING";

    /**
     * Transient worker lease acquired before calling Google Calendar outside the DB lock.
     * {@code meetingNextAttemptAt} stores the lease expiry timestamp so a crashed JVM
     * recovers automatically after restart without causing duplicate remote inserts.
     */
    public static final String IN_PROGRESS = "IN_PROGRESS";

    /** Valid {@code https://meet.google.com/...} URL created and persisted. */
    public static final String READY = "READY";

    /** Transient creation/update failure; eligible for retry while {@code meetingNextAttemptAt != null}. */
    public static final String FAILED = "FAILED";

    /** Terminal non-retryable or exhausted creation failure — never polled again by scheduler. */
    public static final String FAILED_PERMANENT = "FAILED_PERMANENT";

    /** Appointment was cancelled; linked Google Calendar event is queued for deletion. */
    public static final String CANCEL_PENDING = "CANCEL_PENDING";

    /** Terminal exhausted cancellation failure — requires manual admin cleanup; never loops forever. */
    public static final String CANCEL_FAILED = "CANCEL_FAILED";

    /** Meeting cancelled and remote Google Calendar event removed (or absent). */
    public static final String CANCELLED = "CANCELLED";

    private MeetingStatus() {
    }
}
