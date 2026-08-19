package com.karnaclinic.controller;

import java.util.List;

import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import com.karnaclinic.entity.Prescription;
import com.karnaclinic.service.PrescriptionPdfService;
import com.karnaclinic.service.PrescriptionService;

import lombok.RequiredArgsConstructor;

@RestController
@RequestMapping("/api/prescription")
@RequiredArgsConstructor
@CrossOrigin(origins = {
        "http://localhost:5173",
        "https://karna-clinic-frontend.vercel.app",
        "https://www.karnaclinic.com"
})
public class PrescriptionController {

    private final PrescriptionService prescriptionService;

    private final PrescriptionPdfService prescriptionPdfService;

    /*
     * SAVE PRESCRIPTION
     */
    @PostMapping
    public Prescription savePrescription(
            @RequestBody Prescription prescription) {

        return prescriptionService.savePrescription(prescription);
    }

    /*
     * OLD SAVE SUPPORT
     */
    @PostMapping("/save")
    public Prescription savePrescriptionOld(
            @RequestBody Prescription prescription) {

        return prescriptionService.savePrescription(prescription);
    }

    /*
     * DOCTOR / ADMIN VIEW
     */
    @GetMapping("/{appointmentId}")
    public Prescription getPrescription(
            @PathVariable String appointmentId) {

        return prescriptionService.getPrescription(appointmentId);
    }

    /*
     * PUBLIC PRESCRIPTION VIEW
     */
    @GetMapping("/view/{appointmentId}")
    public Prescription publicPrescription(
            @PathVariable String appointmentId) {

        return prescriptionService.getPrescription(appointmentId);
    }

    /*
     * SEARCH PRESCRIPTION
     */
    @GetMapping("/search/{appointmentId}")
    public Prescription searchPrescription(
            @PathVariable String appointmentId) {

        return prescriptionService.searchPrescription(appointmentId);
    }

    /*
     * DOCTOR PRESCRIPTION HISTORY
     */
    @GetMapping("/doctor/{doctorId}")
    public List<Prescription> doctorHistory(
            @PathVariable Long doctorId) {

        return prescriptionService.getDoctorPrescriptions(doctorId);
    }

    /*
     * ============================================================
     * PUBLIC PRESCRIPTION PDF
     * ============================================================
     *
     * This endpoint is used by WhatsApp Cloud API.
     *
     * Example:
     *
     * https://karna-clinic-backend.onrender.com
     * /api/prescription/pdf/80
     *
     */
    @GetMapping("/pdf/{appointmentId}")
    public ResponseEntity<byte[]> getPrescriptionPdf(
            @PathVariable String appointmentId) {

        Prescription prescription =
                prescriptionService.getPrescription(appointmentId);

        byte[] pdf =
                prescriptionPdfService.generatePrescriptionPdf(prescription);

        return ResponseEntity.ok()
                .header(
                        HttpHeaders.CONTENT_DISPOSITION,
                        "inline; filename=\"Karna-Clinic-Prescription-" +
                                appointmentId +
                                ".pdf\""
                )
                .contentType(MediaType.APPLICATION_PDF)
                .contentLength(pdf.length)
                .body(pdf);
    }
}