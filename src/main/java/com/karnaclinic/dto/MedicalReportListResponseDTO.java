package com.karnaclinic.dto;

import java.util.List;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * Safe response envelope listing authorized medical reports for an appointment, plus an
 * honest indicator if legacy unmigrated disk references exist in {@code medical_reports}.
 */
@Data
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class MedicalReportListResponseDTO {

    private String appointmentId;
    private List<MedicalReportResponseDTO> reports;
    private boolean legacyReportsAvailable;
    private String legacyNote;
}
