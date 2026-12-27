package com.karnaclinic.service;

import java.time.ZonedDateTime;
import java.util.List;

/**
 * Abstraction over Google OAuth and Google Calendar API calls so {@code MeetingService}
 * and {@code GoogleOAuthService} can be tested deterministically with mocks and without
 * real Google credentials or network traffic.
 */
public interface GoogleCalendarGateway {

    /** Exchanges a one-time authorization code for access and optional offline refresh tokens. */
    TokenExchangeResult exchangeAuthorizationCode(String code, String redirectUri);

    /** Uses a stored offline refresh token to mint a fresh short-lived access token. */
    AccessTokenResult refreshAccessToken(String refreshToken);

    /**
     * Creates a Google Calendar event with an auto-generated Google Meet conference
     * ({@code conferenceDataVersion = 1}, deterministic {@code requestId}).
     */
    CalendarMeetingResult createMeetEvent(String accessToken, CalendarEventCommand command);

    /** Updates start/end time or summary of an existing Google Calendar event on reschedule. */
    CalendarMeetingResult updateMeetEvent(String accessToken, String googleEventId, CalendarEventCommand command);

    /** Deletes a calendar event on cancellation (implementations treat 404/410 as already removed). */
    void deleteEvent(String accessToken, String googleEventId);

    /**
     * Best-effort revocation of an OAuth refresh/access token at Google's revocation endpoint.
     * Returns {@code true} only when Google confirms revocation (HTTP 200).
     */
    default boolean revokeToken(String token) {
        return false;
    }

    record TokenExchangeResult(
            String accessToken,
            long expiresInSeconds,
            String refreshToken,
            String scopes) {
    }

    record AccessTokenResult(
            String accessToken,
            long expiresInSeconds) {
    }

    record CalendarEventCommand(
            String summary,
            String description,
            ZonedDateTime startTime,
            ZonedDateTime endTime,
            String requestId,
            List<String> attendeeEmails) {
    }

    record CalendarMeetingResult(
            String googleEventId,
            String meetUrl) {
    }

    /** Runtime exception carrying a sanitized machine-readable code safe to persist/log. */
    class GoogleApiException extends RuntimeException {
        private final String errorCode;
        private final boolean retryable;
        private final boolean authRevoked;

        public GoogleApiException(String errorCode, String message, boolean retryable, boolean authRevoked, Throwable cause) {
            super(message, cause);
            this.errorCode = errorCode;
            this.retryable = retryable;
            this.authRevoked = authRevoked;
        }

        public String getErrorCode() {
            return errorCode;
        }

        public boolean isRetryable() {
            return retryable;
        }

        public boolean isAuthRevoked() {
            return authRevoked;
        }
    }
}
