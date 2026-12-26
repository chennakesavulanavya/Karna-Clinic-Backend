package com.karnaclinic.service;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.Base64;

import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

/**
 * Encrypts and decrypts Google OAuth refresh tokens at rest using AES-256-GCM.
 *
 * <p><b>Why strict 32-byte key + minimum payload validation (GM-CR-10)?</b></p>
 * <ul>
 *   <li>Requires {@code GOOGLE_TOKEN_ENCRYPTION_KEY} to decode as an exact 32-byte (256-bit)
 *       Base64 key instead of hashing weak arbitrary passphrases with unsalted SHA-256.</li>
 *   <li>Rejects payloads shorter than {@code 28} bytes (12-byte IV + 16-byte GCM auth tag)
 *       before invoking the cipher so truncated/corrupted rows fail clearly.</li>
 * </ul>
 */
@Service
public class GoogleTokenCryptoService {

    private static final String ALGORITHM = "AES/GCM/NoPadding";
    private static final int KEY_LENGTH_BYTES = 32;
    private static final int IV_LENGTH_BYTES = 12;
    private static final int TAG_LENGTH_BITS = 128;
    private static final int TAG_LENGTH_BYTES = TAG_LENGTH_BITS / 8;
    private static final int MIN_PAYLOAD_BYTES = IV_LENGTH_BYTES + TAG_LENGTH_BYTES;

    private final String configuredKey;
    private final SecureRandom secureRandom = new SecureRandom();

    public GoogleTokenCryptoService(
            @Value("${GOOGLE_TOKEN_ENCRYPTION_KEY:}") String configuredKey) {
        this.configuredKey = configuredKey;
    }

    /**
     * Encrypts a plaintext OAuth refresh token into Base64 {@code [12-byte IV || ciphertext || 16-byte tag]}.
     */
    public String encrypt(String plaintext) {
        if (plaintext == null || plaintext.isBlank()) {
            throw new IllegalArgumentException("Refresh token must not be blank.");
        }
        try {
            byte[] iv = new byte[IV_LENGTH_BYTES];
            secureRandom.nextBytes(iv);

            Cipher cipher = Cipher.getInstance(ALGORITHM);
            cipher.init(Cipher.ENCRYPT_MODE, deriveKey(), new GCMParameterSpec(TAG_LENGTH_BITS, iv));
            byte[] cipherBytes = cipher.doFinal(plaintext.getBytes(StandardCharsets.UTF_8));

            ByteBuffer buffer = ByteBuffer.allocate(iv.length + cipherBytes.length);
            buffer.put(iv);
            buffer.put(cipherBytes);
            return Base64.getEncoder().encodeToString(buffer.array());
        } catch (IllegalStateException ex) {
            throw ex;
        } catch (Exception ex) {
            throw new IllegalStateException("Failed to encrypt Google OAuth token.", ex);
        }
    }

    /**
     * Decrypts a Base64-encoded AES-256-GCM blob produced by {@link #encrypt(String)}.
     */
    public String decrypt(String encodedCiphertext) {
        if (encodedCiphertext == null || encodedCiphertext.isBlank()) {
            throw new IllegalArgumentException("Encrypted token must not be blank.");
        }
        try {
            byte[] payload = Base64.getDecoder().decode(encodedCiphertext);
            if (payload.length < MIN_PAYLOAD_BYTES) {
                throw new IllegalStateException("Encrypted token payload is truncated or corrupted.");
            }
            byte[] iv = new byte[IV_LENGTH_BYTES];
            byte[] cipherBytes = new byte[payload.length - IV_LENGTH_BYTES];
            System.arraycopy(payload, 0, iv, 0, IV_LENGTH_BYTES);
            System.arraycopy(payload, IV_LENGTH_BYTES, cipherBytes, 0, cipherBytes.length);

            Cipher cipher = Cipher.getInstance(ALGORITHM);
            cipher.init(Cipher.DECRYPT_MODE, deriveKey(), new GCMParameterSpec(TAG_LENGTH_BITS, iv));
            byte[] plainBytes = cipher.doFinal(cipherBytes);
            return new String(plainBytes, StandardCharsets.UTF_8);
        } catch (IllegalStateException ex) {
            throw ex;
        } catch (Exception ex) {
            throw new IllegalStateException("Failed to decrypt Google OAuth token.", ex);
        }
    }

    /** Fails closed unless {@code GOOGLE_TOKEN_ENCRYPTION_KEY} is a valid Base64-encoded 32-byte key. */
    private SecretKeySpec deriveKey() {
        if (configuredKey == null || configuredKey.isBlank()) {
            throw new IllegalStateException("GOOGLE_TOKEN_ENCRYPTION_KEY is not configured.");
        }
        byte[] decoded;
        try {
            decoded = Base64.getDecoder().decode(configuredKey.trim());
        } catch (IllegalArgumentException ex) {
            throw new IllegalStateException(
                    "GOOGLE_TOKEN_ENCRYPTION_KEY must be valid Base64 encoding exactly 32 bytes.", ex);
        }
        if (decoded.length != KEY_LENGTH_BYTES) {
            throw new IllegalStateException(
                    "GOOGLE_TOKEN_ENCRYPTION_KEY must decode to exactly 32 bytes (256 bits).");
        }
        return new SecretKeySpec(decoded, "AES");
    }
}
