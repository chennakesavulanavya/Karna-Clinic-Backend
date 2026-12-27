package com.karnaclinic.security;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicLong;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.mockito.InOrder;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.SimpleTransactionStatus;

import com.karnaclinic.config.ValidationExceptionHandler;
import com.karnaclinic.controller.DoctorController;
import com.karnaclinic.controller.DoctorReassignmentController;
import com.karnaclinic.dto.DoctorActiveRequestDTO;
import com.karnaclinic.dto.DoctorReassignmentDTOs.AppointmentReviewItemDTO;
import com.karnaclinic.dto.DoctorReassignmentDTOs.ReassignmentResultDTO;
import com.karnaclinic.dto.PublicDoctorDTO;
import com.karnaclinic.dto.ReassignAppointmentRequestDTO;
import com.karnaclinic.entity.AdminSettings;
import com.karnaclinic.entity.Appointment;
import com.karnaclinic.entity.AppointmentReassignment;
import com.karnaclinic.entity.Doctor;
import com.karnaclinic.entity.DoctorRole;
import com.karnaclinic.repository.AppointmentReassignmentRepository;
import com.karnaclinic.repository.AppointmentRepository;
import com.karnaclinic.repository.DoctorRepository;
import com.karnaclinic.service.AdminSettingsService;
import com.karnaclinic.service.AppointmentReassignmentService;
import com.karnaclinic.service.DoctorService;
import com.karnaclinic.service.EmailService;
import com.karnaclinic.service.FileValidationService;
import com.karnaclinic.service.MeetingService;
import com.karnaclinic.service.SupabaseStorageService;
import com.karnaclinic.service.WhatsAppService;
import com.karnaclinic.service.impl.DoctorServiceImpl;

/**
 * Phase 3.5.12 regression and security tests covering:
 * <ul>
 *   <li>Forward-only {@code V9} single-admin guard and {@code V10} reassignment audit SQL.</li>
 *   <li>Strict {@code BearerTokenAuthFilter} {@code is_admin = TRUE} alignment for doctor admins.</li>
 *   <li>Doctor lifecycle: active vs. available, deactivation/reactivation, public visibility,
 *       and {@code 409 Conflict} protection for referenced deletes.</li>
 *   <li>Admin-reviewed upcoming {@code BOOKED} appointment reassignment in {@code Asia/Kolkata},
 *       lock ordering ({@code Doctor} before {@code Appointment}), slot conflict checks,
 *       {@code LEFT_FOR_ADMIN} fallback, and non-blocking Calendar/email/WhatsApp updates.</li>
 * </ul>
 */
class Phase3512DoctorLifecycleAndReassignmentTests {

    private static final String TEST_SECRET = "synthetic-phase3512-auth-secret-32-bytes-minimum!!";

    // 2026-12-26T05:30:00Z == 2026-12-26 11:00 AM Asia/Kolkata
    private static final Clock FIXED_CLOCK =
            Clock.fixed(Instant.parse("2026-12-26T05:30:00Z"), ZoneOffset.UTC);

    @AfterEach
    void clearSecurityContext() {
        SecurityContextHolder.clearContext();
    }

    // -------------------------------------------------------------------------
    // 1. V9 and V10 SQL Static Verification
    // -------------------------------------------------------------------------

    @Test
    void v9MigrationEnforcesSingleAdminWithoutHardcodedIdentityOrMutations() throws Exception {
        String sql = Files.readString(
                Path.of("src/main/resources/db/migration/V9__single_admin_doctor_guard.sql"),
                StandardCharsets.UTF_8);

        assertThat(sql).contains("RAISE EXCEPTION");
        assertThat(sql).contains("RAISE NOTICE");
        assertThat(sql).contains("ux_doctors_single_admin");
        assertThat(sql).contains("ON public.doctors (is_admin)");
        assertThat(sql).contains("WHERE is_admin = TRUE");

        // Must NOT hardcode any doctor ID, email, or mutable full_name, and must NOT mutate rows.
        String upper = sql.toUpperCase();
        assertThat(upper).doesNotContain("SRAVANTHI");
        assertThat(upper).doesNotContain("UPDATE PUBLIC.DOCTORS");
        assertThat(upper).doesNotContain("DELETE FROM PUBLIC.DOCTORS");
        assertThat(upper).doesNotContain("INSERT INTO PUBLIC.DOCTORS");
        assertThat(sql).doesNotContain("@");
    }

    @Test
    void v10MigrationDefinesAuditTableWithRestrictFksChecksAndRls() throws Exception {
        String sql = Files.readString(
                Path.of("src/main/resources/db/migration/V10__appointment_reassignments.sql"),
                StandardCharsets.UTF_8);

        assertThat(sql).contains("CREATE TABLE IF NOT EXISTS public.appointment_reassignments");
        assertThat(sql).contains("BIGINT GENERATED BY DEFAULT AS IDENTITY PRIMARY KEY");
        assertThat(sql).contains("REFERENCES public.appointments (id)");
        assertThat(sql).contains("REFERENCES public.doctors (id)");
        assertThat(sql).contains("ON DELETE RESTRICT");
        assertThat(sql).doesNotContain("ON DELETE CASCADE");
        assertThat(sql).contains("chk_appt_reassign_outcome");
        assertThat(sql).contains("chk_appt_reassign_target_doctor");
        assertThat(sql).contains("chk_appt_reassign_calendar_status");
        assertThat(sql).contains("chk_appt_reassign_patient_notify");
        assertThat(sql).contains("chk_appt_reassign_doctor_notify");
        assertThat(sql).contains("ALTER TABLE public.appointment_reassignments ENABLE ROW LEVEL SECURITY;");
        assertThat(sql).doesNotContain("CREATE POLICY");
    }

    // -------------------------------------------------------------------------
    // 2. BearerTokenAuthFilter Single-Admin Alignment
    // -------------------------------------------------------------------------

    @Test
    void bearerFilterRejectsDoctorAdminTokenWhenIsAdminIsFalse() throws Exception {
        AuthTokenService tokenService = new AuthTokenService(TEST_SECRET);
        DoctorRepository doctorRepo = mock(DoctorRepository.class);
        AdminSettingsService settingsService = mock(AdminSettingsService.class);
        BearerTokenAuthFilter filter = new BearerTokenAuthFilter(tokenService, doctorRepo, settingsService);

        Doctor mismatched = doctor(5L, "Mismatch Doc", true, true, DoctorRole.ADMIN, false);
        when(doctorRepo.findById(5L)).thenReturn(Optional.of(mismatched));

        String token = tokenService.issueToken("5", "ADMIN");
        MockHttpServletRequest req = new MockHttpServletRequest();
        req.addHeader("Authorization", "Bearer " + token);

        filter.doFilter(req, new MockHttpServletResponse(), new MockFilterChain());

        assertThat(SecurityContextHolder.getContext().getAuthentication()).isNull();
    }

    @Test
    void bearerFilterAcceptsDoctorAdminTokenWhenActiveRoleAdminAndIsAdminTrue() throws Exception {
        AuthTokenService tokenService = new AuthTokenService(TEST_SECRET);
        DoctorRepository doctorRepo = mock(DoctorRepository.class);
        AdminSettingsService settingsService = mock(AdminSettingsService.class);
        BearerTokenAuthFilter filter = new BearerTokenAuthFilter(tokenService, doctorRepo, settingsService);

        Doctor designated = doctor(1L, "Designated Admin", true, true, DoctorRole.ADMIN, true);
        when(doctorRepo.findById(1L)).thenReturn(Optional.of(designated));

        String token = tokenService.issueToken("1", "ADMIN");
        MockHttpServletRequest req = new MockHttpServletRequest();
        req.addHeader("Authorization", "Bearer " + token);

        filter.doFilter(req, new MockHttpServletResponse(), new MockFilterChain());

        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        assertThat(auth).isNotNull();
        assertThat(auth.getName()).isEqualTo("1");
        assertThat(auth.getAuthorities()).extracting("authority").containsExactly("ROLE_ADMIN");
    }

    @Test
    void bearerFilterRejectsInactiveDoctorAdminAndPreservesAdminSettingsStamp() throws Exception {
        AuthTokenService tokenService = new AuthTokenService(TEST_SECRET);
        DoctorRepository doctorRepo = mock(DoctorRepository.class);
        AdminSettingsService settingsService = mock(AdminSettingsService.class);
        BearerTokenAuthFilter filter = new BearerTokenAuthFilter(tokenService, doctorRepo, settingsService);

        Doctor inactiveAdmin = doctor(1L, "Inactive Admin", false, false, DoctorRole.ADMIN, true);
        when(doctorRepo.findById(1L)).thenReturn(Optional.of(inactiveAdmin));

        MockHttpServletRequest req1 = new MockHttpServletRequest();
        req1.addHeader("Authorization", "Bearer " + tokenService.issueToken("1", "ADMIN"));
        filter.doFilter(req1, new MockHttpServletResponse(), new MockFilterChain());
        assertThat(SecurityContextHolder.getContext().getAuthentication()).isNull();

        AdminSettings settings = new AdminSettings();
        settings.setUsername("clinicadmin");
        settings.setPassword("$2a$10$syntheticHashValueForUnitTestOnly123456789012345");
        when(settingsService.getAdminSettings()).thenReturn(settings);

        String stampedSubject = tokenService.buildAdminSubject(settings.getUsername(), settings.getPassword());
        MockHttpServletRequest req2 = new MockHttpServletRequest();
        req2.addHeader("Authorization", "Bearer " + tokenService.issueToken(stampedSubject, "ADMIN"));
        filter.doFilter(req2, new MockHttpServletResponse(), new MockFilterChain());
        assertThat(SecurityContextHolder.getContext().getAuthentication()).isNotNull();
        assertThat(SecurityContextHolder.getContext().getAuthentication().getAuthorities())
                .extracting("authority").containsExactly("ROLE_ADMIN");
    }

    @Test
    void bearerFilterRejectsInactiveDoctorRoleToken() throws Exception {
        AuthTokenService tokenService = new AuthTokenService(TEST_SECRET);
        DoctorRepository doctorRepo = mock(DoctorRepository.class);
        AdminSettingsService settingsService = mock(AdminSettingsService.class);
        BearerTokenAuthFilter filter = new BearerTokenAuthFilter(tokenService, doctorRepo, settingsService);

        Doctor inactive = doctor(7L, "Former Doctor", false, false, DoctorRole.DOCTOR, false);
        when(doctorRepo.findById(7L)).thenReturn(Optional.of(inactive));

        MockHttpServletRequest req = new MockHttpServletRequest();
        req.addHeader("Authorization", "Bearer " + tokenService.issueToken("7", "DOCTOR"));
        filter.doFilter(req, new MockHttpServletResponse(), new MockFilterChain());
        assertThat(SecurityContextHolder.getContext().getAuthentication()).isNull();
    }

    // -------------------------------------------------------------------------
    // 3. Doctor Lifecycle Service & Controller
    // -------------------------------------------------------------------------

    @Test
    void doctorServiceDeactivationDisablesAvailabilityAndReactivationDoesNotReEnable() {
        DoctorRepository repo = mock(DoctorRepository.class);
        PasswordEncoder encoder = mock(PasswordEncoder.class);
        DoctorServiceImpl service = new DoctorServiceImpl(repo, encoder);

        Doctor doc = doctor(2L, "Dr. Active", true, true, DoctorRole.DOCTOR, false);
        when(repo.findById(2L)).thenReturn(Optional.of(doc));
        when(repo.save(any(Doctor.class))).thenAnswer(inv -> inv.getArgument(0));

        Doctor deactivated = service.setDoctorActive(2L, false, "1");
        assertThat(deactivated.getActive()).isFalse();
        assertThat(deactivated.getAvailable()).isFalse();

        Doctor reactivated = service.setDoctorActive(2L, true, "1");
        assertThat(reactivated.getActive()).isTrue();
        assertThat(reactivated.getAvailable()).isFalse();
    }

    @Test
    void doctorServiceToggleAvailabilityBlocksInactiveDoctorAndIsNullSafe() {
        DoctorRepository repo = mock(DoctorRepository.class);
        PasswordEncoder encoder = mock(PasswordEncoder.class);
        DoctorServiceImpl service = new DoctorServiceImpl(repo, encoder);

        Doctor inactive = doctor(3L, "Dr. Inactive", false, null, DoctorRole.DOCTOR, false);
        when(repo.findById(3L)).thenReturn(Optional.of(inactive));
        assertThatThrownBy(() -> service.toggleAvailability(3L))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("inactive");

        Doctor activeNullAvail = doctor(4L, "Dr. Active Null", true, null, DoctorRole.DOCTOR, false);
        when(repo.findById(4L)).thenReturn(Optional.of(activeNullAvail));
        when(repo.save(any(Doctor.class))).thenAnswer(inv -> inv.getArgument(0));

        Doctor toggled = service.toggleAvailability(4L);
        assertThat(toggled.getAvailable()).isTrue();
    }

    @Test
    void doctorControllerPublicAndLifecycleEndpointsEnforceVisibilityAndConflicts() {
        DoctorService doctorService = mock(DoctorService.class);
        DoctorRepository doctorRepo = mock(DoctorRepository.class);
        DoctorController controller = new DoctorController(
                doctorService,
                doctorRepo,
                mock(FileValidationService.class),
                mock(SupabaseStorageService.class));

        Doctor activeAvail = doctor(1L, "Dr. Visible", true, true, DoctorRole.DOCTOR, false);
        when(doctorService.getActiveAvailableDoctors()).thenReturn(List.of(activeAvail));

        ResponseEntity<List<PublicDoctorDTO>> publicResp = controller.getAvailableDoctors();
        assertThat(publicResp.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(publicResp.getBody()).extracting(PublicDoctorDTO::getId).containsExactly(1L);
        verify(doctorService).getActiveAvailableDoctors();

        Doctor inactive = doctor(9L, "Dr. Departed", false, false, DoctorRole.DOCTOR, false);
        when(doctorService.getDoctor(9L)).thenReturn(inactive);
        assertThat(controller.getDoctor(9L).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);

        when(doctorService.getDoctor(99L)).thenThrow(new com.karnaclinic.exception.ResourceNotFoundException("Doctor not found"));
        assertThat(controller.getDoctor(99L).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);

        org.mockito.Mockito.doThrow(new DataIntegrityViolationException("fk violation"))
                .when(doctorService).deleteDoctor(9L, null);
        ResponseEntity<?> delConflict = controller.deleteDoctor(9L, null);
        assertThat(delConflict.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(((Map<?, ?>) delConflict.getBody()).get("error")).isEqualTo("DOCTOR_HAS_RECORDS");

        org.mockito.Mockito.doNothing().when(doctorService).deleteDoctor(10L, null);
        assertThat(controller.deleteDoctor(10L, null).getStatusCode()).isEqualTo(HttpStatus.NO_CONTENT);

        when(doctorService.toggleAvailability(9L)).thenThrow(new IllegalStateException("inactive"));
        assertThat(controller.toggleDoctor(9L).getStatusCode()).isEqualTo(HttpStatus.CONFLICT);

        assertThat(controller.setDoctorActive(9L, new DoctorActiveRequestDTO(), null).getStatusCode())
                .isEqualTo(HttpStatus.BAD_REQUEST);

        when(doctorService.setDoctorActive(9L, true, null)).thenReturn(doctor(9L, "Dr. Departed", true, false, DoctorRole.DOCTOR, false));
        DoctorActiveRequestDTO req = new DoctorActiveRequestDTO();
        req.setActive(true);
        assertThat(controller.setDoctorActive(9L, req, null).getStatusCode()).isEqualTo(HttpStatus.OK);
    }

    @Test
    void validationExceptionHandlerReturnsSafe409OnDataIntegrityViolation() {
        ValidationExceptionHandler handler = new ValidationExceptionHandler();
        ResponseEntity<Map<String, Object>> resp =
                handler.handleDataIntegrityViolation(new DataIntegrityViolationException("DETAIL: sensitive SQL"));
        assertThat(resp.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(resp.getBody()).containsEntry("error", "CONFLICT");
        assertThat(String.valueOf(resp.getBody().get("message"))).doesNotContain("SQL");
    }

    // -------------------------------------------------------------------------
    // 4. AppointmentReassignmentService Eligibility, Lock Order & Resilience
    // -------------------------------------------------------------------------

    @Test
    void evaluateIneligibilityEnforcesBookedAndFutureIstBoundaries() {
        AppointmentReassignmentService svc = newService(
                mock(AppointmentRepository.class),
                mock(DoctorRepository.class),
                mock(AppointmentReassignmentRepository.class),
                mock(MeetingService.class),
                mock(EmailService.class),
                mock(WhatsAppService.class));

        LocalDate today = LocalDate.of(2026, 12, 26);
        LocalTime now = LocalTime.of(11, 0);

        assertThat(svc.evaluateIneligibilityReason(appt(1L, "BOOKED", today.plusDays(1), "10:00 AM", 2L), today, now)).isNull();
        assertThat(svc.evaluateIneligibilityReason(appt(2L, "BOOKED", today, "11:30 AM", 2L), today, now)).isNull();
        assertThat(svc.evaluateIneligibilityReason(appt(3L, "BOOKED", today, "11:00 AM", 2L), today, now))
                .contains("Elapsed");
        assertThat(svc.evaluateIneligibilityReason(appt(4L, "BOOKED", today, "10:30 AM", 2L), today, now))
                .contains("Elapsed");
        assertThat(svc.evaluateIneligibilityReason(appt(5L, "BOOKED", today.minusDays(1), "10:00 AM", 2L), today, now))
                .contains("Past");
        assertThat(svc.evaluateIneligibilityReason(appt(6L, "PENDING_PAYMENT", today.plusDays(1), "10:00 AM", 2L), today, now))
                .contains("BOOKED");
        assertThat(svc.evaluateIneligibilityReason(appt(7L, "IN_PROGRESS", today.plusDays(1), "10:00 AM", 2L), today, now))
                .contains("BOOKED");
        assertThat(svc.evaluateIneligibilityReason(appt(8L, "COMPLETED", today.plusDays(1), "10:00 AM", 2L), today, now))
                .contains("BOOKED");
        assertThat(svc.evaluateIneligibilityReason(appt(9L, "CANCELLED", today.plusDays(1), "10:00 AM", 2L), today, now))
                .contains("BOOKED");
    }

    @Test
    void reassignLocksDoctorBeforeAppointmentPreservesFieldsAndToleratesExternalFailures() {
        AppointmentRepository apptRepo = mock(AppointmentRepository.class);
        DoctorRepository doctorRepo = mock(DoctorRepository.class);
        AppointmentReassignmentRepository auditRepo = mock(AppointmentReassignmentRepository.class);
        MeetingService meetingService = mock(MeetingService.class);
        EmailService emailService = mock(EmailService.class);
        WhatsAppService whatsAppService = mock(WhatsAppService.class);

        Doctor target = doctor(10L, "Dr. Target", true, true, DoctorRole.DOCTOR, false);
        target.setSpecialization("Cardiology");
        target.setEmail("target@example.invalid");
        target.setPhone("9876543210");

        Appointment booked = appt(100L, "BOOKED", LocalDate.of(2026, 12, 27), "2:00 PM", 2L);
        booked.setDoctorName("Dr. Former");
        booked.setPaymentStatus("PAID");
        booked.setPaymentId("pay_synth_123");
        booked.setGoogleEventId("evt_synth_123");
        booked.setMeetingLink("https://meet.google.com/abc-defg-hij");
        booked.setEmail("patient@example.invalid");
        booked.setPhone("9123456789");

        AtomicLong auditIds = new AtomicLong(1);
        when(doctorRepo.findByIdForUpdate(10L)).thenReturn(Optional.of(target));
        when(apptRepo.findByIdForUpdate(100L)).thenReturn(Optional.of(booked));
        when(apptRepo.existsActiveBookingForSlotExcludingId(eq(10L), any(), eq("2:00 PM"), anyList(), eq(100L)))
                .thenReturn(false);
        when(apptRepo.save(any(Appointment.class))).thenAnswer(inv -> inv.getArgument(0));
        when(auditRepo.save(any(AppointmentReassignment.class))).thenAnswer(inv -> {
            AppointmentReassignment a = inv.getArgument(0);
            if (a.getId() == null) {
                a.setId(auditIds.getAndIncrement());
            }
            return a;
        });
        when(auditRepo.findById(1L)).thenAnswer(inv -> Optional.of(
                AppointmentReassignment.builder()
                        .id(1L)
                        .appointmentId(100L)
                        .previousDoctorId(2L)
                        .newDoctorId(10L)
                        .adminActor("admin-1")
                        .outcome(AppointmentReassignment.OUTCOME_REASSIGNED)
                        .build()));

        // Simulate ALL external integrations failing — DB reassignment MUST remain committed!
        when(meetingService.refreshCalendarEventAfterReassignment(any()))
                .thenThrow(new RuntimeException("Calendar outage"));
        when(emailService.sendAppointmentReassignedPatient(any(), any()))
                .thenThrow(new RuntimeException("Brevo outage"));
        when(whatsAppService.sendAppointmentReassignedPatient(any(), any()))
                .thenReturn(false);
        when(emailService.sendAppointmentReassignedDoctor(any(), any()))
                .thenReturn(false);
        when(whatsAppService.sendAppointmentReassignedDoctor(any(), any()))
                .thenThrow(new RuntimeException("Meta outage"));

        AppointmentReassignmentService svc = newService(
                apptRepo, doctorRepo, auditRepo, meetingService, emailService, whatsAppService);

        ReassignAppointmentRequestDTO req = new ReassignAppointmentRequestDTO();
        req.setTargetDoctorId(10L);
        req.setReason("Doctor departed");

        ReassignmentResultDTO res = svc.reassignAppointment(100L, req, "admin-1");

        // Verify deadlock-safe lock order: Doctor BEFORE Appointment!
        InOrder order = inOrder(doctorRepo, apptRepo);
        order.verify(doctorRepo).findByIdForUpdate(10L);
        order.verify(apptRepo).findByIdForUpdate(100L);

        assertThat(res.getOutcome()).isEqualTo(AppointmentReassignment.OUTCOME_REASSIGNED);
        assertThat(res.getPreviousDoctorId()).isEqualTo(2L);
        assertThat(res.getNewDoctorId()).isEqualTo(10L);
        assertThat(res.getStatus()).isEqualTo("BOOKED");
        assertThat(res.getCalendarSyncStatus()).isEqualTo(AppointmentReassignment.SYNC_FAILED);
        assertThat(res.getPatientNotifyStatus()).isEqualTo(AppointmentReassignment.NOTIFY_FAILED);
        assertThat(res.getDoctorNotifyStatus()).isEqualTo(AppointmentReassignment.NOTIFY_FAILED);

        // Verify payment, status, and existing Meet URL are preserved intact.
        assertThat(booked.getDoctorId()).isEqualTo(10L);
        assertThat(booked.getDoctorName()).isEqualTo("Dr. Target");
        assertThat(booked.getSpecialization()).isEqualTo("Cardiology");
        assertThat(booked.getStatus()).isEqualTo("BOOKED");
        assertThat(booked.getPaymentStatus()).isEqualTo("PAID");
        assertThat(booked.getPaymentId()).isEqualTo("pay_synth_123");
        assertThat(booked.getMeetingLink()).isEqualTo("https://meet.google.com/abc-defg-hij");
    }

    @Test
    void leaveForAdminPreservesAppointmentAndRecordsAuditRowWithoutExternalCalls() {
        AppointmentRepository apptRepo = mock(AppointmentRepository.class);
        DoctorRepository doctorRepo = mock(DoctorRepository.class);
        AppointmentReassignmentRepository auditRepo = mock(AppointmentReassignmentRepository.class);
        MeetingService meetingService = mock(MeetingService.class);
        EmailService emailService = mock(EmailService.class);
        WhatsAppService whatsAppService = mock(WhatsAppService.class);

        Appointment booked = appt(101L, "BOOKED", LocalDate.of(2026, 12, 27), "3:00 PM", 2L);
        when(apptRepo.findByIdForUpdate(101L)).thenReturn(Optional.of(booked));
        when(auditRepo.save(any(AppointmentReassignment.class))).thenAnswer(inv -> {
            AppointmentReassignment a = inv.getArgument(0);
            a.setId(55L);
            return a;
        });

        AppointmentReassignmentService svc = newService(
                apptRepo, doctorRepo, auditRepo, meetingService, emailService, whatsAppService);

        ReassignAppointmentRequestDTO req = new ReassignAppointmentRequestDTO();
        req.setLeaveForAdmin(true);
        req.setReason("No replacement free");

        ReassignmentResultDTO res = svc.reassignAppointment(101L, req, "admin-1");

        assertThat(res.getOutcome()).isEqualTo(AppointmentReassignment.OUTCOME_LEFT_FOR_ADMIN);
        assertThat(res.getNewDoctorId()).isNull();
        assertThat(res.getCalendarSyncStatus()).isEqualTo(AppointmentReassignment.SYNC_NOT_REQUIRED);
        assertThat(res.getPatientNotifyStatus()).isEqualTo(AppointmentReassignment.NOTIFY_SKIPPED);
        assertThat(res.getDoctorNotifyStatus()).isEqualTo(AppointmentReassignment.NOTIFY_SKIPPED);
        assertThat(booked.getDoctorId()).isEqualTo(2L);
        verify(apptRepo, never()).save(any());
        verify(meetingService, never()).refreshCalendarEventAfterReassignment(any());
        verify(emailService, never()).sendAppointmentReassignedPatient(any(), any());
    }

    @Test
    void reassignRejectsInactiveUnavailableAndSlotConflictingTargets() {
        AppointmentRepository apptRepo = mock(AppointmentRepository.class);
        DoctorRepository doctorRepo = mock(DoctorRepository.class);
        AppointmentReassignmentRepository auditRepo = mock(AppointmentReassignmentRepository.class);
        AppointmentReassignmentService svc = newService(
                apptRepo, doctorRepo, auditRepo,
                mock(MeetingService.class), mock(EmailService.class), mock(WhatsAppService.class));

        ReassignAppointmentRequestDTO req = new ReassignAppointmentRequestDTO();
        req.setTargetDoctorId(10L);

        when(doctorRepo.findByIdForUpdate(10L)).thenReturn(Optional.of(doctor(10L, "Inactive", false, false, DoctorRole.DOCTOR, false)));
        assertThatThrownBy(() -> svc.reassignAppointment(100L, req, "admin"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("inactive");

        when(doctorRepo.findByIdForUpdate(10L)).thenReturn(Optional.of(doctor(10L, "Unavailable", true, false, DoctorRole.DOCTOR, false)));
        assertThatThrownBy(() -> svc.reassignAppointment(100L, req, "admin"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("unavailable");

        when(doctorRepo.findByIdForUpdate(10L)).thenReturn(Optional.of(doctor(10L, "Busy", true, true, DoctorRole.DOCTOR, false)));
        when(apptRepo.findByIdForUpdate(100L)).thenReturn(Optional.of(appt(100L, "BOOKED", LocalDate.of(2026, 12, 27), "4:00 PM", 2L)));
        when(apptRepo.existsActiveBookingForSlotExcludingId(eq(10L), any(), eq("4:00 PM"), anyList(), eq(100L)))
                .thenReturn(true);
        assertThatThrownBy(() -> svc.reassignAppointment(100L, req, "admin"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("already has a booking");
        verify(auditRepo, never()).save(any());
    }

    @Test
    void listUpcomingIncludesCandidateSlotAvailabilityAndControllerMapsConflictTo409() {
        AppointmentRepository apptRepo = mock(AppointmentRepository.class);
        DoctorRepository doctorRepo = mock(DoctorRepository.class);
        AppointmentReassignmentService svc = newService(
                apptRepo, doctorRepo, mock(AppointmentReassignmentRepository.class),
                mock(MeetingService.class), mock(EmailService.class), mock(WhatsAppService.class));

        Doctor departing = doctor(2L, "Dr. Departing", false, false, DoctorRole.DOCTOR, false);
        Doctor adminDoc = doctor(1L, "Dr. Admin", true, true, DoctorRole.ADMIN, true);
        Doctor busyDoc = doctor(3L, "Dr. Busy", true, true, DoctorRole.DOCTOR, false);
        Appointment futureBooked = appt(200L, "BOOKED", LocalDate.of(2026, 12, 28), "10:00 AM", 2L);
        Appointment pastStatus = appt(201L, "COMPLETED", LocalDate.of(2026, 12, 28), "11:00 AM", 2L);

        when(doctorRepo.findById(2L)).thenReturn(Optional.of(departing));
        when(apptRepo.findByDoctorIdAndAppointmentDateGreaterThanEqualOrderByAppointmentDateAscSlotAsc(eq(2L), any()))
                .thenReturn(List.of(futureBooked, pastStatus));
        when(doctorRepo.findByActiveTrueAndAvailableTrueOrderByDisplayOrderAsc())
                .thenReturn(List.of(adminDoc, busyDoc));
        when(apptRepo.existsActiveBookingForSlotExcludingId(eq(1L), any(), eq("10:00 AM"), anyList(), eq(200L)))
                .thenReturn(false);
        when(apptRepo.existsActiveBookingForSlotExcludingId(eq(3L), any(), eq("10:00 AM"), anyList(), eq(200L)))
                .thenReturn(true);

        List<AppointmentReviewItemDTO> items = svc.listAppointmentsForDoctorDeparture(2L);
        assertThat(items).hasSize(2);
        assertThat(items.get(0).isEligibleForReassignment()).isTrue();
        assertThat(items.get(0).getCandidateDoctors()).hasSize(2);
        assertThat(items.get(0).getCandidateDoctors().get(0).getSlotFree()).isTrue();
        assertThat(items.get(0).getCandidateDoctors().get(0).getIsAdmin()).isTrue();
        assertThat(items.get(0).getCandidateDoctors().get(1).getSlotFree()).isFalse();
        assertThat(items.get(1).isEligibleForReassignment()).isFalse();
        assertThat(items.get(1).getCandidateDoctors()).isEmpty();

        // Controller maps DataIntegrityViolationException (unique slot index race) to HTTP 409.
        AppointmentReassignmentService mockSvc = mock(AppointmentReassignmentService.class);
        when(mockSvc.reassignAppointment(anyLong(), any(), any()))
                .thenThrow(new DataIntegrityViolationException("ux_appointments_doctor_date_slot_active"));
        DoctorReassignmentController controller = new DoctorReassignmentController(mockSvc);
        ResponseEntity<?> resp = controller.reassignAppointment(200L, new ReassignAppointmentRequestDTO(), null);
        assertThat(resp.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(((Map<?, ?>) resp.getBody()).get("error")).isEqualTo("REASSIGNMENT_CONFLICT");
    }

    // -------------------------------------------------------------------------
    // Helpers
    // -------------------------------------------------------------------------

    private AppointmentReassignmentService newService(
            AppointmentRepository apptRepo,
            DoctorRepository doctorRepo,
            AppointmentReassignmentRepository auditRepo,
            MeetingService meetingService,
            EmailService emailService,
            WhatsAppService whatsAppService) {
        PlatformTransactionManager txManager = new PlatformTransactionManager() {
            @Override
            public TransactionStatus getTransaction(org.springframework.transaction.TransactionDefinition def) {
                return new SimpleTransactionStatus();
            }

            @Override
            public void commit(TransactionStatus status) {}

            @Override
            public void rollback(TransactionStatus status) {}
        };
        try {
            var ctor = AppointmentReassignmentService.class.getDeclaredConstructor(
                    AppointmentRepository.class,
                    DoctorRepository.class,
                    AppointmentReassignmentRepository.class,
                    MeetingService.class,
                    EmailService.class,
                    WhatsAppService.class,
                    PlatformTransactionManager.class,
                    Clock.class);
            ctor.setAccessible(true);
            return ctor.newInstance(
                    apptRepo, doctorRepo, auditRepo, meetingService, emailService, whatsAppService, txManager, FIXED_CLOCK);
        } catch (Exception ex) {
            throw new RuntimeException("Failed to construct AppointmentReassignmentService for test", ex);
        }
    }

    private Doctor doctor(Long id, String name, Boolean active, Boolean available, DoctorRole role, Boolean isAdmin) {
        Doctor d = new Doctor();
        d.setId(id);
        d.setFullName(name);
        d.setSpecialization("General Medicine");
        d.setActive(active);
        d.setAvailable(available);
        d.setRole(role);
        d.setIsAdmin(isAdmin);
        return d;
    }

    private Appointment appt(Long id, String status, LocalDate date, String slot, Long doctorId) {
        Appointment a = new Appointment();
        a.setId(id);
        a.setAppointmentId("KC-SYNTH-" + id);
        a.setStatus(status);
        a.setAppointmentDate(date);
        a.setSlot(slot);
        a.setDoctorId(doctorId);
        a.setFullName("Synthetic Patient");
        return a;
    }
}
