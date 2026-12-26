package com.karnaclinic.service;

import java.io.IOException;
import java.util.List;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import com.google.api.client.auth.oauth2.TokenResponseException;
import com.google.api.client.googleapis.auth.oauth2.GoogleAuthorizationCodeTokenRequest;
import com.google.api.client.googleapis.auth.oauth2.GoogleRefreshTokenRequest;
import com.google.api.client.googleapis.auth.oauth2.GoogleTokenResponse;
import com.google.api.client.googleapis.json.GoogleJsonResponseException;
import com.google.api.client.http.HttpRequestInitializer;
import com.google.api.client.http.javanet.NetHttpTransport;
import com.google.api.client.json.gson.GsonFactory;
import com.google.api.client.util.DateTime;
import com.google.api.services.calendar.Calendar;
import com.google.api.services.calendar.model.ConferenceData;
import com.google.api.services.calendar.model.ConferenceSolutionKey;
import com.google.api.services.calendar.model.CreateConferenceRequest;
import com.google.api.services.calendar.model.EntryPoint;
import com.google.api.services.calendar.model.Event;
import com.google.api.services.calendar.model.EventAttendee;
import com.google.api.services.calendar.model.EventDateTime;

/**
 * Production {@link GoogleCalendarGateway} backed by Google's official OAuth 2.0 and
 * Calendar v3 Java client libraries.
 *
 * <p><b>Why explicit timeouts?</b> Default Google HTTP transports can stall indefinitely
 * on network drops; capping connect at 10s and read at 15s protects Tomcat threads on
 * Render's constrained Free plan (512 MB RAM, 0.1 CPU).</p>
 *
 * <p><b>Conference creation rule:</b> Always requests Google Meet creation through
 * {@code conferenceData.createRequest} with {@code conferenceDataVersion=1} and
 * {@code conferenceSolutionKey.type="hangoutsMeet"}. Never constructs meeting URLs
 * manually.</p>
 */
@Component
public class GoogleCalendarApiGateway implements GoogleCalendarGateway {

    /**
     * Minimum required scope to create, update, and delete clinic consultation events
     * with Google Meet links — avoids requesting broader full-calendar-settings access.
     */
    public static final String CALENDAR_EVENTS_SCOPE = "https://www.googleapis.com/auth/calendar.events";

    private static final int CONNECT_TIMEOUT_MS = 10_000;
    private static final int READ_TIMEOUT_MS = 15_000;
    private static final String APPLICATION_NAME = "Karna Clinic";
    private static final String PRIMARY_CALENDAR = "primary";

    private final String clientId;
    private final String clientSecret;
    private final NetHttpTransport httpTransport = new NetHttpTransport();
    private final GsonFactory jsonFactory = GsonFactory.getDefaultInstance();

    public GoogleCalendarApiGateway(
            @Value("${google.client.id:${GOOGLE_CLIENT_ID:}}") String clientId,
            @Value("${google.client.secret:${GOOGLE_CLIENT_SECRET:}}") String clientSecret) {
        this.clientId = clientId;
        this.clientSecret = clientSecret;
    }

    @Override
    public TokenExchangeResult exchangeAuthorizationCode(String code, String redirectUri) {
        ensureClientConfigured();
        try {
            GoogleTokenResponse response = new GoogleAuthorizationCodeTokenRequest(
                    httpTransport,
                    jsonFactory,
                    clientId,
                    clientSecret,
                    code,
                    redirectUri)
                    .setRequestInitializer(timeoutInitializer(null))
                    .execute();

            long expiresIn = response.getExpiresInSeconds() != null ? response.getExpiresInSeconds() : 3600L;
            return new TokenExchangeResult(
                    response.getAccessToken(),
                    expiresIn,
                    response.getRefreshToken(),
                    response.getScope());
        } catch (TokenResponseException ex) {
            String err = ex.getDetails() != null && ex.getDetails().getError() != null
                    ? ex.getDetails().getError()
                    : "TOKEN_EXCHANGE_FAILED";
            throw new GoogleApiException(err, "Google authorization code exchange failed.", false, false, ex);
        } catch (IOException ex) {
            throw new GoogleApiException("GOOGLE_NETWORK_ERROR", "Network error exchanging Google auth code.", true, false, ex);
        }
    }

    @Override
    public AccessTokenResult refreshAccessToken(String refreshToken) {
        ensureClientConfigured();
        try {
            GoogleTokenResponse response = new GoogleRefreshTokenRequest(
                    httpTransport,
                    jsonFactory,
                    refreshToken,
                    clientId,
                    clientSecret)
                    .setRequestInitializer(timeoutInitializer(null))
                    .execute();

            long expiresIn = response.getExpiresInSeconds() != null ? response.getExpiresInSeconds() : 3600L;
            return new AccessTokenResult(response.getAccessToken(), expiresIn);
        } catch (TokenResponseException ex) {
            String error = ex.getDetails() != null && ex.getDetails().getError() != null
                    ? ex.getDetails().getError()
                    : "REFRESH_FAILED";
            boolean revoked = "invalid_grant".equalsIgnoreCase(error);
            throw new GoogleApiException(
                    revoked ? "REFRESH_TOKEN_REVOKED" : error,
                    "Google access token refresh failed.",
                    !revoked,
                    revoked,
                    ex);
        } catch (IOException ex) {
            throw new GoogleApiException("GOOGLE_NETWORK_ERROR", "Network error refreshing Google access token.", true, false, ex);
        }
    }

    private static final char[] BASE32_HEX = "0123456789abcdefghijklmnopqrstuv".toCharArray();

    /**
     * Derives a deterministic, RFC-4648 base32hex Google Calendar event ID (32 chars,
     * lowercase {@code 0-9a-v}) from the appointment request key.
     *
     * <p><b>Why set a deterministic {@code event.id} in addition to {@code requestId}?</b>
     * {@code conferenceData.createRequest.requestId} only deduplicates the Meet conference;
     * two racing {@code events.insert} calls without a fixed {@code event.id} still create
     * two separate Calendar events. With a deterministic {@code event.id}, Google Calendar
     * rejects the second insert with HTTP {@code 409 Conflict}, allowing safe recovery of
     * the single existing event (GM-CR-05).</p>
     */
    public static String deriveDeterministicEventId(String requestKey) {
        try {
            byte[] digest = java.security.MessageDigest.getInstance("SHA-256")
                    .digest(("kc-cal-evt:" + requestKey).getBytes(java.nio.charset.StandardCharsets.UTF_8));
            StringBuilder out = new StringBuilder(32);
            int buffer = 0;
            int bitsLeft = 0;
            for (int i = 0; i < 20; i++) {
                buffer = (buffer << 8) | (digest[i] & 0xff);
                bitsLeft += 8;
                while (bitsLeft >= 5) {
                    out.append(BASE32_HEX[(buffer >> (bitsLeft - 5)) & 31]);
                    bitsLeft -= 5;
                }
            }
            if (bitsLeft > 0) {
                out.append(BASE32_HEX[(buffer << (5 - bitsLeft)) & 31]);
            }
            return out.toString();
        } catch (Exception ex) {
            throw new IllegalStateException("Failed to derive deterministic Calendar event ID.", ex);
        }
    }

    @Override
    public CalendarMeetingResult createMeetEvent(String accessToken, CalendarEventCommand command) {
        String deterministicEventId = deriveDeterministicEventId(command.requestId());
        try {
            Calendar calendar = buildCalendarClient(accessToken);

            Event event = new Event()
                    .setId(deterministicEventId)
                    .setSummary(command.summary())
                    .setDescription(command.description())
                    .setStart(toEventDateTime(command.startTime()))
                    .setEnd(toEventDateTime(command.endTime()))
                    .setConferenceData(new ConferenceData()
                            .setCreateRequest(new CreateConferenceRequest()
                                    // Deterministic requestId deduplicates the Meet conference creation.
                                    .setRequestId(command.requestId())
                                    .setConferenceSolutionKey(new ConferenceSolutionKey()
                                            .setType("hangoutsMeet"))));

            if (command.attendeeEmails() != null && !command.attendeeEmails().isEmpty()) {
                List<EventAttendee> attendees = command.attendeeEmails().stream()
                        .filter(e -> e != null && !e.isBlank())
                        .map(e -> new EventAttendee().setEmail(e.trim()))
                        .toList();
                event.setAttendees(attendees);
            }

            // conferenceDataVersion=1 is mandatory so Google actually provisions a Meet space.
            Event created = calendar.events()
                    .insert(PRIMARY_CALENDAR, event)
                    .setConferenceDataVersion(1)
                    .setSendUpdates("none")
                    .execute();

            return new CalendarMeetingResult(created.getId(), extractMeetUrl(created));
        } catch (GoogleJsonResponseException ex) {
            // 409 Conflict means a prior racing attempt (or timed-out request) already created
            // this deterministic event remotely — recover it instead of creating a duplicate.
            if (ex.getStatusCode() == 409) {
                return recoverExistingEvent(accessToken, deterministicEventId);
            }
            throw translateCalendarError(ex, "create");
        } catch (IOException ex) {
            throw new GoogleApiException("GOOGLE_NETWORK_ERROR", "Network error creating Google Meet event.", true, false, ex);
        }
    }

    private CalendarMeetingResult recoverExistingEvent(String accessToken, String eventId) {
        try {
            Calendar calendar = buildCalendarClient(accessToken);
            Event existing = calendar.events().get(PRIMARY_CALENDAR, eventId).execute();
            return new CalendarMeetingResult(existing.getId(), extractMeetUrl(existing));
        } catch (GoogleJsonResponseException ex) {
            throw translateCalendarError(ex, "recover");
        } catch (IOException ex) {
            throw new GoogleApiException("GOOGLE_NETWORK_ERROR", "Network error recovering existing Google Meet event.", true, false, ex);
        }
    }

    @Override
    public CalendarMeetingResult updateMeetEvent(String accessToken, String googleEventId, CalendarEventCommand command) {
        try {
            Calendar calendar = buildCalendarClient(accessToken);
            Event existing = calendar.events().get(PRIMARY_CALENDAR, googleEventId).execute();
            existing.setSummary(command.summary())
                    .setDescription(command.description())
                    .setStart(toEventDateTime(command.startTime()))
                    .setEnd(toEventDateTime(command.endTime()));

            Event updated = calendar.events()
                    .update(PRIMARY_CALENDAR, googleEventId, existing)
                    .setConferenceDataVersion(1)
                    .setSendUpdates("none")
                    .execute();

            return new CalendarMeetingResult(updated.getId(), extractMeetUrl(updated));
        } catch (GoogleJsonResponseException ex) {
            throw translateCalendarError(ex, "update");
        } catch (IOException ex) {
            throw new GoogleApiException("GOOGLE_NETWORK_ERROR", "Network error updating Google Meet event.", true, false, ex);
        }
    }

    @Override
    public void deleteEvent(String accessToken, String googleEventId) {
        try {
            Calendar calendar = buildCalendarClient(accessToken);
            calendar.events()
                    .delete(PRIMARY_CALENDAR, googleEventId)
                    .setSendUpdates("none")
                    .execute();
        } catch (GoogleJsonResponseException ex) {
            // 404 (Not Found) or 410 (Gone) means the event was already deleted — idempotent success.
            if (ex.getStatusCode() == 404 || ex.getStatusCode() == 410) {
                return;
            }
            throw translateCalendarError(ex, "delete");
        } catch (IOException ex) {
            throw new GoogleApiException("GOOGLE_NETWORK_ERROR", "Network error deleting Google Meet event.", true, false, ex);
        }
    }

    /**
     * Revokes a Google OAuth refresh token at Google's official revocation endpoint so a
     * disconnected token cannot remain usable remotely. Never logs the token value.
     */
    @Override
    public boolean revokeToken(String token) {
        if (token == null || token.isBlank()) {
            return false;
        }
        try {
            String formBody = "token=" + java.net.URLEncoder.encode(token, java.nio.charset.StandardCharsets.UTF_8);
            var url = new com.google.api.client.http.GenericUrl("https://oauth2.googleapis.com/revoke");
            var content = new com.google.api.client.http.ByteArrayContent(
                    "application/x-www-form-urlencoded",
                    formBody.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            var request = httpTransport.createRequestFactory(timeoutInitializer(null))
                    .buildPostRequest(url, content);
            request.setThrowExceptionOnExecuteError(false);
            var response = request.execute();
            try {
                return response.getStatusCode() == 200;
            } finally {
                response.disconnect();
            }
        } catch (IOException ex) {
            return false;
        }
    }

    private Calendar buildCalendarClient(String accessToken) {
        return new Calendar.Builder(httpTransport, jsonFactory, timeoutInitializer(accessToken))
                .setApplicationName(APPLICATION_NAME)
                .build();
    }

    private HttpRequestInitializer timeoutInitializer(String accessToken) {
        return request -> {
            request.setConnectTimeout(CONNECT_TIMEOUT_MS);
            request.setReadTimeout(READ_TIMEOUT_MS);
            if (accessToken != null && !accessToken.isBlank()) {
                request.getHeaders().setAuthorization("Bearer " + accessToken);
            }
        };
    }

    private EventDateTime toEventDateTime(java.time.ZonedDateTime zonedDateTime) {
        return new EventDateTime()
                .setDateTime(new DateTime(zonedDateTime.toInstant().toEpochMilli()))
                .setTimeZone(zonedDateTime.getZone().getId());
    }

    /**
     * Reads the official Google Meet URL from {@code hangoutLink} or the {@code video}
     * conference entry point. Rejects missing or non-Google-Meet URLs.
     */
    private String extractMeetUrl(Event event) {
        if (event.getHangoutLink() != null && !event.getHangoutLink().isBlank()) {
            return event.getHangoutLink();
        }
        if (event.getConferenceData() != null && event.getConferenceData().getEntryPoints() != null) {
            for (EntryPoint ep : event.getConferenceData().getEntryPoints()) {
                if ("video".equalsIgnoreCase(ep.getEntryPointType())
                        && ep.getUri() != null
                        && !ep.getUri().isBlank()) {
                    return ep.getUri();
                }
            }
        }
        return null;
    }

    private GoogleApiException translateCalendarError(GoogleJsonResponseException ex, String action) {
        int status = ex.getStatusCode();
        boolean authError = status == 401;
        boolean retryable = status == 408 || status == 429 || status >= 500 || authError;
        String code = "GOOGLE_CALENDAR_HTTP_" + status;
        return new GoogleApiException(code, "Google Calendar " + action + " failed (HTTP " + status + ").", retryable, false, ex);
    }

    private void ensureClientConfigured() {
        if (clientId == null || clientId.isBlank() || clientSecret == null || clientSecret.isBlank()) {
            throw new GoogleApiException("GOOGLE_NOT_CONFIGURED", "Google OAuth client credentials are not configured.", false, false, null);
        }
    }
}
