package com.karnaclinic.dto;

import java.time.LocalDate;

import jakarta.validation.constraints.AssertTrue;
import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.Size;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * Explicit request DTO for public {@code POST /api/appointments} creation requests.
 *
 * <p><b>Security &amp; validation invariants (P23-CRIT-01, P25-HIGH-02):</b></p>
 * <ul>
 *   <li>Accepts only patient booking inputs with Jakarta Bean Validation activated via
 *       {@code @Valid} on {@code AppointmentController#createAppointment}.</li>
 *   <li>Any attempt to smuggle server-managed fields ({@code id}, {@code appointmentId},
 *       {@code razorpayOrderId}, {@code paymentId}, {@code paymentStatus}, {@code status},
 *       {@code meetingLink}, {@code meetingStatus}, {@code meetingAccessToken},
 *       {@code googleEventId}) is actively rejected with HTTP 400.</li>
 * </ul>
 */
@Data
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class AppointmentCreateRequestDTO {

    // Server-managed fields captured solely to reject spoofing/reuse attempts explicitly.
    private Long id;
    private String appointmentId;
    private String razorpayOrderId;
    private String paymentId;
    private String paymentStatus;
    private Integer paymentAmount;
    private String status;
    private String meetingLink;
    private String meetingStatus;
    private String meetingProvider;
    private String meetingRequestId;
    private String meetingAccessToken;
    private String googleEventId;

    // Legitimate patient booking inputs.
    @NotBlank(message = "Full name is required.")
    @Size(max = 120, message = "Full name must be 120 characters or fewer.")
    private String fullName;

    @NotNull(message = "Age is required.")
    @Min(value = 0, message = "Age must be between 0 and 120.")
    @Max(value = 120, message = "Age must be between 0 and 120.")
    private Integer age;

    @NotBlank(message = "Phone number is required.")
    @Pattern(regexp = "^(?=(?:.*\\d){10,15}$)[+]?[0-9\\s-]{10,20}$", message = "Phone number must contain 10 to 15 digits.")
    private String phone;

    @Email(message = "Email address format is invalid.")
    @Size(max = 254, message = "Email address must be 254 characters or fewer.")
    private String email;

    @Size(max = 2000, message = "Issue description must be 2000 characters or fewer.")
    private String issue;

    @Size(max = 2000, message = "Investigations summary must be 2000 characters or fewer.")
    private String investigations;

    @NotNull(message = "Appointment date is required.")
    private LocalDate appointmentDate;

    @NotBlank(message = "Appointment slot is required.")
    @Size(max = 32, message = "Appointment slot format is invalid.")
    private String slot;

    @NotNull(message = "Consultation consent is required.")
    @AssertTrue(message = "Consultation consent must be accepted.")
    private Boolean consent;

    @NotNull(message = "A valid doctor ID is required.")
    @Positive(message = "Doctor ID must be positive.")
    private Long doctorId;

    @Size(max = 64, message = "Consultant type must be 64 characters or fewer.")
    private String consultantType;

    @Size(max = 1000, message = "Medical reports value is too long.")
    private String medicalReports;
}
