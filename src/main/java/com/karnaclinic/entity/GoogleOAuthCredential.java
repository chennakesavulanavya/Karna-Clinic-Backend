package com.karnaclinic.entity;

import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;

import com.fasterxml.jackson.annotation.JsonIgnore;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

/**
 * JPA entity mapping the existing {@code public.google_oauth_credentials} table used to
 * persist the clinic's encrypted Google OAuth 2.0 refresh token.
 *
 * <p>Uses fixed primary key {@code 1L} because Karna Clinic connects a single clinic
 * Google Calendar account. {@link #encryptedRefreshToken} is encrypted with AES-256-GCM
 * before persistence and marked {@link JsonIgnore} so it can never be serialized in HTTP
 * responses.</p>
 */
@Entity
@Table(name = "google_oauth_credentials")
@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class GoogleOAuthCredential {

    public static final Long CLINIC_CREDENTIAL_ID = 1L;

    public static final String STATUS_CONNECTED = "CONNECTED";
    public static final String STATUS_DISCONNECTED = "DISCONNECTED";

    @Id
    private Long id;

    /** AES-256-GCM encrypted refresh token (format: base64(iv + ciphertext + tag)). */
    @JsonIgnore
    @Column(name = "encrypted_refresh_token", columnDefinition = "TEXT", nullable = false)
    private String encryptedRefreshToken;

    /** Granted OAuth scopes recorded during consent exchange (minimum: {@code calendar.events}). */
    private String scopes;

    /** Connection state ({@code CONNECTED} or {@code DISCONNECTED}). */
    @Column(nullable = false)
    private String status;

    @Column(name = "connected_at")
    private LocalDateTime connectedAt;

    @Column(name = "updated_at")
    private LocalDateTime updatedAt;

    /** Sanitized machine-readable error code (never raw tokens or exception stacks). */
    @Column(name = "last_error")
    private String lastError;

    /** Returns {@link #connectedAt} as an unambiguous UTC {@link Instant} (zero schema change). */
    public Instant getConnectedAtUtc() {
        return connectedAt != null ? connectedAt.toInstant(ZoneOffset.UTC) : null;
    }

    /** Returns {@link #updatedAt} as an unambiguous UTC {@link Instant} (zero schema change). */
    public Instant getUpdatedAtUtc() {
        return updatedAt != null ? updatedAt.toInstant(ZoneOffset.UTC) : null;
    }
}
