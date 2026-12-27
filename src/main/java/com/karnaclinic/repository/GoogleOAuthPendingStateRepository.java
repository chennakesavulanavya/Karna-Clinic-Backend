package com.karnaclinic.repository;

import java.time.LocalDateTime;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.transaction.annotation.Transactional;

import com.karnaclinic.entity.GoogleOAuthPendingState;

/**
 * Durable repository for single-use Google OAuth CSRF states (P3543-MED-04).
 */
public interface GoogleOAuthPendingStateRepository extends JpaRepository<GoogleOAuthPendingState, String> {

    /**
     * Atomically consumes a matching, unexpired pending OAuth state across all app
     * instances. Returns {@code 1} for the single winning callback and {@code 0} for
     * every replay, mismatch, expiration, or concurrent duplicate.
     */
    @Modifying
    @Transactional
    @Query(value = """
            DELETE FROM public.google_oauth_pending_states
             WHERE nonce_hash = :nonceHash
               AND admin_principal = :adminPrincipal
               AND purpose = :purpose
               AND expires_at > :nowUtc
            """, nativeQuery = true)
    int consumeMatchingState(
            @Param("nonceHash") String nonceHash,
            @Param("adminPrincipal") String adminPrincipal,
            @Param("purpose") String purpose,
            @Param("nowUtc") LocalDateTime nowUtc);

    /** Purges expired pending OAuth state rows without affecting active flows. */
    @Modifying
    @Transactional
    @Query(value = """
            DELETE FROM public.google_oauth_pending_states
             WHERE expires_at <= :nowUtc
            """, nativeQuery = true)
    int deleteExpiredStates(@Param("nowUtc") LocalDateTime nowUtc);
}
