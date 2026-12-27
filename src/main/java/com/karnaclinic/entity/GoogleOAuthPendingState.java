package com.karnaclinic.entity;

import java.time.LocalDateTime;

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
 * JPA entity mapping {@code public.google_oauth_pending_states} (V13) for durable,
 * cross-instance, restart-safe single-use Google OAuth CSRF state consumption.
 *
 * <p>Stores only the SHA-256 hex digest of the random nonce (never the raw nonce,
 * authorization code, or token). All timestamps are stored explicitly in UTC.</p>
 */
@Entity
@Table(name = "google_oauth_pending_states")
@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class GoogleOAuthPendingState {

    @Id
    @Column(name = "nonce_hash", length = 64, nullable = false)
    private String nonceHash;

    @Column(name = "admin_principal", length = 255, nullable = false)
    private String adminPrincipal;

    @Column(name = "purpose", length = 50, nullable = false)
    private String purpose;

    /** UTC expiry timestamp ({@code TIMESTAMP WITHOUT TIME ZONE} for V2/V13 parity). */
    @Column(name = "expires_at", nullable = false)
    private LocalDateTime expiresAt;

    /** UTC creation timestamp. */
    @Column(name = "created_at", nullable = false)
    private LocalDateTime createdAt;
}
