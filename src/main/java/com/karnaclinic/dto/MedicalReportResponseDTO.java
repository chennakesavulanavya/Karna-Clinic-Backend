package com.karnaclinic.dto;

import java.time.LocalDateTime;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * Safe API response DTO describing a single medical report and its freshly minted
 * short-lived signed URL. Intentionally omits {@code storageBucket}, {@code objectKey},
 * and {@code uploadedBySubject}.
 */
@Data
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class MedicalReportResponseDTO {

    private String reportId;
    private String displayFilename;
    private String contentType;
    private Long byteSize;
    private String uploadedByRole;
    private LocalDateTime createdAt;
    private String signedUrl;
    private int expiresInSeconds;
}
