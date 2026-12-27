package com.karnaclinic.service;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import org.springframework.stereotype.Service;
import org.springframework.web.multipart.MultipartFile;

/**
 * Authoritative server-side file validation for medical reports and doctor profile images
 * (P23-HIGH-01, Phase 2.7).
 *
 * <p>Validates <b>all three</b> signals independently before any bytes reach Supabase Storage:
 * file extension, declared MIME type, and actual binary magic-byte signature. Rejects
 * path traversal, null bytes, empty files, oversized files, and MIME-spoofed payloads.
 * Client-supplied filenames are sanitized strictly for UI display and <b>never</b> used as
 * Storage object keys.</p>
 */
@Service
public class FileValidationService {

    public static final long MAX_REPORT_BYTES = 10L * 1024L * 1024L; // 10 MB
    public static final long MAX_DOCTOR_IMAGE_BYTES = 5L * 1024L * 1024L; // 5 MB
    public static final int MAX_REPORTS_PER_APPOINTMENT = 5;

    private static final Set<String> REPORT_EXTENSIONS = Set.of("pdf", "jpg", "jpeg", "png", "webp");
    private static final Set<String> IMAGE_EXTENSIONS = Set.of("jpg", "jpeg", "png", "webp");

    private static final Map<String, String> EXTENSION_TO_CANONICAL_MIME = Map.of(
            "pdf", "application/pdf",
            "jpg", "image/jpeg",
            "jpeg", "image/jpeg",
            "png", "image/png",
            "webp", "image/webp");

    private static final Map<String, Set<String>> ALLOWED_DECLARED_MIMES = Map.of(
            "application/pdf", Set.of("application/pdf"),
            "image/jpeg", Set.of("image/jpeg", "image/jpg", "image/pjpeg"),
            "image/png", Set.of("image/png"),
            "image/webp", Set.of("image/webp"));

    /** Verified file payload ready for upload using a server-generated UUID object key. */
    public record ValidatedFile(
            byte[] bytes,
            String canonicalContentType,
            String extension,
            String displayFilename,
            String sha256Hex,
            long byteSize) {
    }

    public ValidatedFile validateMedicalReport(MultipartFile file) {
        return validate(file, REPORT_EXTENSIONS, MAX_REPORT_BYTES, "medical report");
    }

    public ValidatedFile validateDoctorImage(MultipartFile file) {
        return validate(file, IMAGE_EXTENSIONS, MAX_DOCTOR_IMAGE_BYTES, "doctor image");
    }

    /** Generates a collision-free, path-safe private object key scoped to an appointment. */
    public String buildMedicalReportObjectKey(String appointmentRef, String validatedExtension) {
        if (appointmentRef == null || !appointmentRef.matches("^[A-Za-z0-9_-]{3,64}$")) {
            throw new IllegalArgumentException("Invalid appointment reference for storage key.");
        }
        if (!REPORT_EXTENSIONS.contains(validatedExtension)) {
            throw new IllegalArgumentException("Unsupported medical report extension.");
        }
        return "appointments/" + appointmentRef + "/" + UUID.randomUUID() + "." + validatedExtension;
    }

    /** Generates a collision-free, path-safe object key for doctor profile images. */
    public String buildDoctorImageObjectKey(String validatedExtension) {
        if (!IMAGE_EXTENSIONS.contains(validatedExtension)) {
            throw new IllegalArgumentException("Unsupported doctor image extension.");
        }
        return "doctors/" + UUID.randomUUID() + "." + validatedExtension;
    }

    private ValidatedFile validate(
            MultipartFile file,
            Set<String> allowedExtensions,
            long maxBytes,
            String label) {

        if (file == null || file.isEmpty()) {
            throw new IllegalArgumentException("Uploaded " + label + " file is empty.");
        }
        if (file.getSize() > maxBytes) {
            throw new IllegalArgumentException(
                    "Uploaded " + label + " exceeds the " + (maxBytes / (1024 * 1024)) + " MB size limit.");
        }

        String rawName = file.getOriginalFilename();
        if (rawName == null || rawName.isBlank()) {
            throw new IllegalArgumentException("Uploaded " + label + " filename is missing.");
        }
        if (rawName.indexOf('\0') >= 0
                || rawName.contains("..")
                || rawName.contains("/")
                || rawName.contains("\\")) {
            throw new IllegalArgumentException("Uploaded " + label + " filename is invalid.");
        }

        String extension = extractSafeExtension(rawName);
        if (!allowedExtensions.contains(extension)) {
            throw new IllegalArgumentException(
                    "Unsupported file format for " + label + ". Allowed: " + String.join(", ", allowedExtensions).toUpperCase(Locale.ENGLISH) + ".");
        }

        String canonicalMime = EXTENSION_TO_CANONICAL_MIME.get(extension);
        String declaredMime = file.getContentType() != null
                ? file.getContentType().trim().toLowerCase(Locale.ENGLISH)
                : "";
        // Strip optional MIME parameters such as "; charset=..." before allowlist check.
        int semicolon = declaredMime.indexOf(';');
        if (semicolon >= 0) {
            declaredMime = declaredMime.substring(0, semicolon).trim();
        }
        Set<String> acceptedDeclared = ALLOWED_DECLARED_MIMES.getOrDefault(canonicalMime, Set.of());
        if (declaredMime.isBlank() || !acceptedDeclared.contains(declaredMime)) {
            throw new IllegalArgumentException("Declared file MIME type does not match the file extension.");
        }

        byte[] bytes;
        try {
            bytes = file.getBytes();
        } catch (Exception ex) {
            throw new IllegalArgumentException("Unable to read uploaded " + label + " file.");
        }
        if (bytes.length == 0) {
            throw new IllegalArgumentException("Uploaded " + label + " file is empty.");
        }
        if (bytes.length > maxBytes) {
            throw new IllegalArgumentException(
                    "Uploaded " + label + " exceeds the " + (maxBytes / (1024 * 1024)) + " MB size limit.");
        }

        if (!matchesMagicBytes(canonicalMime, bytes)) {
            throw new IllegalArgumentException("File content signature does not match the declared format.");
        }

        String displayName = sanitizeDisplayFilename(rawName, extension);
        String checksum = computeSha256Hex(bytes);
        return new ValidatedFile(bytes, canonicalMime, extension, displayName, checksum, bytes.length);
    }

    private String extractSafeExtension(String rawName) {
        String trimmed = rawName.trim();
        int lastDot = trimmed.lastIndexOf('.');
        if (lastDot <= 0 || lastDot == trimmed.length() - 1) {
            return "";
        }
        return trimmed.substring(lastDot + 1).toLowerCase(Locale.ENGLISH);
    }

    private boolean matchesMagicBytes(String canonicalMime, byte[] bytes) {
        return switch (canonicalMime) {
            case "application/pdf" ->
                    bytes.length >= 5
                            && bytes[0] == '%'
                            && bytes[1] == 'P'
                            && bytes[2] == 'D'
                            && bytes[3] == 'F'
                            && bytes[4] == '-';
            case "image/jpeg" ->
                    bytes.length >= 3
                            && (bytes[0] & 0xFF) == 0xFF
                            && (bytes[1] & 0xFF) == 0xD8
                            && (bytes[2] & 0xFF) == 0xFF;
            case "image/png" ->
                    bytes.length >= 8
                            && (bytes[0] & 0xFF) == 0x89
                            && bytes[1] == 'P'
                            && bytes[2] == 'N'
                            && bytes[3] == 'G'
                            && (bytes[4] & 0xFF) == 0x0D
                            && (bytes[5] & 0xFF) == 0x0A
                            && (bytes[6] & 0xFF) == 0x1A
                            && (bytes[7] & 0xFF) == 0x0A;
            case "image/webp" ->
                    bytes.length >= 12
                            && bytes[0] == 'R'
                            && bytes[1] == 'I'
                            && bytes[2] == 'F'
                            && bytes[3] == 'F'
                            && bytes[8] == 'W'
                            && bytes[9] == 'E'
                            && bytes[10] == 'B'
                            && bytes[11] == 'P';
            default -> false;
        };
    }

    /** Produces a safe UI display label (no paths, commas, quotes, HTML/control chars). */
    private String sanitizeDisplayFilename(String rawName, String extension) {
        String cleaned = rawName.trim()
                .replaceAll("[\\r\\n\\t\\x00-\\x1F\\x7F]", "")
                .replace(",", "_")
                .replace("\"", "")
                .replace("'", "")
                .replace("<", "")
                .replace(">", "");
        if (cleaned.length() > 200) {
            String suffix = "." + extension;
            int maxBase = Math.max(1, 200 - suffix.length());
            cleaned = cleaned.substring(0, maxBase) + suffix;
        }
        return cleaned.isBlank() ? ("report." + extension) : cleaned;
    }

    private String computeSha256Hex(byte[] bytes) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] hash = digest.digest(bytes);
            StringBuilder sb = new StringBuilder(64);
            for (byte b : hash) {
                sb.append(String.format("%02x", b));
            }
            return sb.toString();
        } catch (Exception ex) {
            throw new IllegalStateException("Unable to compute file checksum.");
        }
    }

    /** Validates that a caller-supplied URL/path is never misinterpreted as a Storage object key. */
    public static boolean isSafeReportId(String reportId) {
        return reportId != null && reportId.matches("^RPT-[A-F0-9]{16}$");
    }

    @SuppressWarnings("unused")
    private static byte[] utf8(String s) {
        return s.getBytes(StandardCharsets.UTF_8);
    }
}
