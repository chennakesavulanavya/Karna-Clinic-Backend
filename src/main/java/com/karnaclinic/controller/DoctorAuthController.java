package com.karnaclinic.controller;

import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import com.karnaclinic.dto.DoctorLoginRequestDTO;
import com.karnaclinic.dto.DoctorLoginResponseDTO;
import com.karnaclinic.service.DoctorAuthService;

@RestController
@RequestMapping("/api/doctor")
@CrossOrigin(origins = {
        "http://localhost:5173",
        "https://karnaclinic.com",
        "https://www.karnaclinic.com",
        "https://karna-clinic-frontend.vercel.app"
})
public class DoctorAuthController {

    private final DoctorAuthService doctorAuthService;

    public DoctorAuthController(
            DoctorAuthService doctorAuthService) {

        this.doctorAuthService = doctorAuthService;
    }

    @PostMapping("/login")
    public ResponseEntity<?> login(
            @RequestBody DoctorLoginRequestDTO request) {

        try {

            DoctorLoginResponseDTO response =
                    doctorAuthService.login(request);

            return ResponseEntity.ok(response);

        } catch (RuntimeException ex) {

            return ResponseEntity.badRequest()
                    .body(ex.getMessage());
        }

    }

}