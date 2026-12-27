package com.karnaclinic.entity;

import java.time.LocalDateTime;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * Metadata entity for a private medical report stored in Supabase Storage
 * ({@code public.appointment_reports}, migration {@code V6__appointment_reports.sql}).
 *
 * <p><b>Security invariants:</b></p>
 * <ul>
 *   <li>Stores only the UUID-based private {@code objectKey} — never a public URL or
 *       signed URL. Signed URLs are minted on demand with a 300-second expiry.</li>
 *   <li>{@code displayFilename} is sanitized for UI presentation only and is never used
 *       as the Storage path.</li>
 *   <li>Reports are never auto-deleted ({@code ON DELETE RESTRICT} FK on
 *       {@code appointment_id}).</li>
 * </ul>
 */
@Entity
@Table(name = "appointment_reports")
@Data
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class AppointmentReport {

    public static final String STATUS_ACTIVE = "ACTIVE";
    public static final String STATUS_ARCHIVED = "ARCHIVED";

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "report_id", nullable = false, unique = true, length = 64)
    private String reportId;

    @Column(name = "appointment_id", nullable = false)
    private Long appointmentId;

    @Column(name = "storage_bucket", nullable = false, length = 100)
    private String storageBucket;

    @Column(name = "object_key", nullable = false, unique = true, length = 512)
    private String objectKey;

    @Column(name = "display_filename", nullable = false, length = 255)
    private String displayFilename;

    @Column(name = "content_type", nullable = false, length = 100)
    private String contentType;

    @Column(name = "byte_size", nullable = false)
    private Long byteSize;

    @Column(name = "sha256_checksum", length = 64)
    private String sha256Checksum;

    @Column(name = "uploaded_by_role", nullable = false, length = 32)
    private String uploadedByRole;

    @Column(name = "uploaded_by_subject", nullable = false, length = 255)
    private String uploadedBySubject;

    @Builder.Default
    @Column(name = "status", nullable = false, length = 32)
    private String status = STATUS_ACTIVE;

    @Column(name = "created_at", nullable = false)
    private LocalDateTime createdAt;
}
