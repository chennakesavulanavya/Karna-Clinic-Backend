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
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.Test;
import org.mockito.InOrder;
import org.springframework.dao.CannotAcquireLockException;
import org.springframework.dao.PessimisticLockingFailureException;
import org.springframework.http.MediaType;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.SimpleTransactionStatus;

import com.karnaclinic.config.ValidationExceptionHandler;
import com.karnaclinic.controller.DoctorController;
import com.karnaclinic.controller.DoctorReassignmentController;
import com.karnaclinic.controller.MeetingController;
import com.karnaclinic.dto.DoctorReassignmentDTOs.ReassignmentResultDTO;
import com.karnaclinic.dto.DoctorRequestDTO;
import com.karnaclinic.dto.ReassignAppointmentRequestDTO;
import com.karnaclinic.entity.Appointment;
import com.karnaclinic.entity.AppointmentReassignment;
import com.karnaclinic.entity.Doctor;
import com.karnaclinic.entity.DoctorRole;
import com.karnaclinic.exception.ResourceNotFoundException;
import com.karnaclinic.repository.AppointmentReassignmentRepository;
import com.karnaclinic.repository.AppointmentRepository;
import com.karnaclinic.repository.DoctorRepository;
import com.karnaclinic.service.AppointmentReassignmentService;
import com.karnaclinic.service.AppointmentService;
import com.karnaclinic.service.DoctorService;
import com.karnaclinic.service.EmailService;
import com.karnaclinic.service.FileValidationService;
import com.karnaclinic.service.GoogleCalendarGateway;
import com.karnaclinic.service.GoogleOAuthService;
import com.karnaclinic.service.MeetingAccessService;
import com.karnaclinic.service.MeetingService;
import com.karnaclinic.service.SupabaseStorageService;
import com.karnaclinic.service.WhatsAppService;
import com.karnaclinic.service.impl.DoctorServiceImpl;

/**
 * Phase 3.5.14 controlled remediation tests covering every Phase 3.5.13 finding:
 * P3513-HIGH-01, P3513-HIGH-02, P3513-MED-01, P3513-MED-02, P3513-MED-03 (V11),
 * P3513-MED-04 (V12), P3513-LOW-01, and P3513-LOW-02.
 */
class Phase3514RemediationTests {

    // 2026-12-26T05:30:00Z == 2026-12-26 11:00 AM Asia/Kolkata
    private static final Clock FIXED_CLOCK =
            Clock.fixed(Instant.parse("2026-12-26T05:30:00Z"), ZoneOffset.UTC);

    // -------------------------------------------------------------------------
    // P3513-HIGH-01: Self-deactivation & designated-admin deactivation protection
    // -------------------------------------------------------------------------

    @Test
    void high01_blocksSelfAndDesignatedAdminDeactivationIncludingLegacyAdmin() {
        DoctorRepository repo = mock(DoctorRepository.class);
        DoctorServiceImpl service = new DoctorServiceImpl(repo, mock(PasswordEncoder.class));

        Doctor designated = doctor(1L, "Designated", true, true, DoctorRole.ADMIN, true);
        Doctor normal = doctor(2L, "Normal", true, true, DoctorRole.DOCTOR, false);
        when(repo.findById(1L)).thenReturn(Optional.of(designated));
        when(repo.findById(2L)).thenReturn(Optional.of(normal));
        when(repo.save(any(Doctor.class))).thenAnswer(inv -> inv.getArgument(0));

        // Self-deactivation by normal doctor (if somehow holding ADMIN) blocked.
        assertThatThrownBy(() -> service.setDoctorActive(2L, false, "2"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("your own account");

        // Designated-admin deactivation by self, another doctor ID, or legacy admin_settings blocked.
        assertThatThrownBy(() -> service.setDoctorActive(1L, false, "1"))
                .isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> service.setDoctorActive(1L, false, "99"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("designated admin");
        assertThatThrownBy(() -> service.setDoctorActive(1L, false, "admin:hmacstamp"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("designated admin");

        // Normal doctor deactivation by authorized admin succeeds and disables availability.
        Doctor deactivated = service.setDoctorActive(2L, false, "1");
        assertThat(deactivated.getActive()).isFalse();
        assertThat(deactivated.getAvailable()).isFalse();

        // Reactivation restores active only (available stays false).
        Doctor reactivated = service.setDoctorActive(2L, true, "1");
        assertThat(reactivated.getActive()).isTrue();
        assertThat(reactivated.getAvailable()).isFalse();
    }

    @Test
    void high01_controllerReturns409ForProhibitedDeactivation() throws Exception {
        DoctorService doctorService = mock(DoctorService.class);
        DoctorController controller = new DoctorController(
                doctorService, mock(DoctorRepository.class),
                mock(FileValidationService.class), mock(SupabaseStorageService.class));
        MockMvc mvc = MockMvcBuilders.standaloneSetup(controller)
                .setControllerAdvice(new ValidationExceptionHandler())
                .build();

        when(doctorService.setDoctorActive(1L, false, "admin:abc"))
                .thenThrow(new IllegalStateException("The designated admin doctor account cannot be deactivated."));

        Authentication legacyAdmin = new UsernamePasswordAuthenticationToken(
                "admin:abc", null, List.of(new SimpleGrantedAuthority("ROLE_ADMIN")));

        mvc.perform(put("/api/doctors/admin/1/active")
                        .principal(legacyAdmin)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"active\":false}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.error").value("DEACTIVATION_NOT_ALLOWED"));
    }

    // -------------------------------------------------------------------------
    // P3513-HIGH-02: Inactive-doctor availability invariant on updateDoctor
    // -------------------------------------------------------------------------

    @Test
    void high02_updateDoctorRejectsAvailableTrueWhenInactiveAndCannotEscalateRole() {
        DoctorRepository repo = mock(DoctorRepository.class);
        PasswordEncoder encoder = mock(PasswordEncoder.class);
        when(encoder.encode(any())).thenReturn("$2a$10$synthetic");
        DoctorServiceImpl service = new DoctorServiceImpl(repo, encoder);

        Doctor inactive = doctor(4L, "Former", false, false, DoctorRole.DOCTOR, false);
        when(repo.findById(4L)).thenReturn(Optional.of(inactive));
        when(repo.save(any(Doctor.class))).thenAnswer(inv -> inv.getArgument(0));

        DoctorRequestDTO tryEnable = new DoctorRequestDTO();
        tryEnable.setFullName("Former");
        tryEnable.setAvailable(true);
        assertThatThrownBy(() -> service.updateDoctor(4L, tryEnable))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("inactive");
        verify(repo, never()).save(any());

        // Null or false available stays false on inactive doctor.
        DoctorRequestDTO keepOff = new DoctorRequestDTO();
        keepOff.setFullName("Former Updated");
        keepOff.setAvailable(null);
        Doctor saved = service.updateDoctor(4L, keepOff);
        assertThat(saved.getActive()).isFalse();
        assertThat(saved.getAvailable()).isFalse();
        assertThat(saved.getRole()).isEqualTo(DoctorRole.DOCTOR);
        assertThat(saved.getIsAdmin()).isFalse();

        // New doctor creation always forces DOCTOR role & isAdmin=false.
        DoctorRequestDTO createReq = new DoctorRequestDTO();
        createReq.setFullName("New Doc");
        createReq.setEmail("new@example.invalid");
        createReq.setPassword("secret");
        createReq.setAvailable(true);
        Doctor created = service.createDoctor(createReq);
        assertThat(created.getRole()).isEqualTo(DoctorRole.DOCTOR);
        assertThat(created.getIsAdmin()).isFalse();

        // Reactivation keeps available=false; explicit toggleAvailability enables afterward.
        Doctor reactivated = service.setDoctorActive(4L, true, "1");
        assertThat(reactivated.getActive()).isTrue();
        assertThat(reactivated.getAvailable()).isFalse();
        Doctor toggled = service.toggleAvailability(4L);
        assertThat(toggled.getAvailable()).isTrue();
    }

    // -------------------------------------------------------------------------
    // P3513-MED-01: Standardized HTTP 404 for missing doctor/appointment resources
    // -------------------------------------------------------------------------

    @Test
    void med01_missingResourcesMapTo404AcrossDoctorAndReassignmentEndpoints() throws Exception {
        DoctorRepository doctorRepo = mock(DoctorRepository.class);
        when(doctorRepo.findById(404L)).thenReturn(Optional.empty());
        when(doctorRepo.findByIsAdminTrue()).thenReturn(Optional.empty());
        DoctorServiceImpl realDoctorService = new DoctorServiceImpl(doctorRepo, mock(PasswordEncoder.class));

        DoctorController doctorController = new DoctorController(
                realDoctorService, doctorRepo,
                mock(FileValidationService.class), mock(SupabaseStorageService.class));
        AppointmentReassignmentService reassignSvc = mock(AppointmentReassignmentService.class);
        when(reassignSvc.listAppointmentsForDoctorDeparture(404L))
                .thenThrow(new ResourceNotFoundException("Doctor not found."));
        when(reassignSvc.reassignAppointment(eq(404L), any(), any()))
                .thenThrow(new ResourceNotFoundException("Appointment not found."));
        DoctorReassignmentController reassignController = new DoctorReassignmentController(reassignSvc);

        MockMvc mvc = MockMvcBuilders.standaloneSetup(doctorController, reassignController)
                .setControllerAdvice(new ValidationExceptionHandler())
                .build();

        mvc.perform(get("/api/doctors/admin-doctor")).andExpect(status().isNotFound());
        mvc.perform(get("/api/doctors/404")).andExpect(status().isNotFound());
        mvc.perform(put("/api/doctors/admin/404")
                        .contentType(MediaType.APPLICATION_JSON).content("{\"fullName\":\"X\"}"))
                .andExpect(status().isNotFound());
        mvc.perform(put("/api/doctors/admin/404/toggle")).andExpect(status().isNotFound());
        mvc.perform(put("/api/doctors/admin/404/active")
                        .contentType(MediaType.APPLICATION_JSON).content("{\"active\":true}"))
                .andExpect(status().isNotFound());
        mvc.perform(put("/api/doctors/admin/404")
                        .contentType(MediaType.APPLICATION_JSON).content("{\"available\":true}"))
                .andExpect(status().isNotFound());
        mvc.perform(delete("/api/doctors/admin/404")).andExpect(status().isNoContent());
        mvc.perform(get("/api/admin/consultations/doctors/404/upcoming-appointments"))
                .andExpect(status().isNotFound());
        mvc.perform(post("/api/admin/consultations/appointments/404/reassign")
                        .contentType(MediaType.APPLICATION_JSON).content("{\"targetDoctorId\":1}"))
                .andExpect(status().isNotFound());

        // Inactive doctor update returns 409 via MockMvc.
        when(doctorRepo.findById(5L)).thenReturn(Optional.of(doctor(5L, "Off", false, false, DoctorRole.DOCTOR, false)));
        mvc.perform(put("/api/doctors/admin/5")
                        .contentType(MediaType.APPLICATION_JSON).content("{\"fullName\":\"Off\",\"available\":true}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.error").value("DOCTOR_INACTIVE"));
    }

    // -------------------------------------------------------------------------
    // P3513-MED-02: Global Doctor -> Appointment lock order & lock-failure 409
    // -------------------------------------------------------------------------

    @Test
    void med02_rescheduleMeetingLocksDoctorBeforeAppointmentAndRejectsConcurrentDoctorChange() {
        AppointmentRepository apptRepo = mock(AppointmentRepository.class);
        DoctorRepository doctorRepo = mock(DoctorRepository.class);
        MeetingAccessService accessService = mock(MeetingAccessService.class);
        GoogleCalendarGateway calendar = mock(GoogleCalendarGateway.class);

        Doctor doc = doctor(2L, "Dr. Two", true, true, DoctorRole.DOCTOR, false);
        Appointment appt = booked(50L, LocalDate.of(2026, 12, 27), "10:00 AM", 2L, "Dr. Two");
        when(apptRepo.findById(50L)).thenReturn(Optional.of(appt));
        when(doctorRepo.findByIdForUpdate(2L)).thenReturn(Optional.of(doc));
        when(apptRepo.findByIdForUpdate(50L)).thenReturn(Optional.of(appt));
        when(apptRepo.existsActiveBookingForSlotExcludingId(eq(2L), any(), any(), anyList(), eq(50L)))
                .thenReturn(false);
        when(apptRepo.save(any())).thenAnswer(inv -> inv.getArgument(0));
        when(calendar.updateMeetEvent(any(), any(), any()))
                .thenReturn(new GoogleCalendarGateway.CalendarMeetingResult("evt-1", "https://meet.google.com/abc-defg-hij"));

        MeetingService meetingService = new MeetingService(
                apptRepo, doctorRepo, mock(GoogleOAuthService.class), calendar,
                accessService, mock(EmailService.class), mock(WhatsAppService.class),
                txManager(), FIXED_CLOCK);

        meetingService.rescheduleMeeting(50L, LocalDate.of(2026, 12, 28), "11:00 AM");

        InOrder order = inOrder(doctorRepo, apptRepo);
        order.verify(doctorRepo).findByIdForUpdate(2L);
        order.verify(apptRepo).findByIdForUpdate(50L);

        // Concurrent reassignment changed doctorId between unlocked pre-read (2) and locked read (9) -> 409 conflict!
        Appointment reassigned = booked(51L, LocalDate.of(2026, 12, 27), "10:00 AM", 9L, "Dr. Nine");
        Appointment stale = booked(51L, LocalDate.of(2026, 12, 27), "10:00 AM", 2L, "Dr. Two");
        when(apptRepo.findById(51L)).thenReturn(Optional.of(stale));
        when(apptRepo.findByIdForUpdate(51L)).thenReturn(Optional.of(reassigned));

        assertThatThrownBy(() -> meetingService.rescheduleMeeting(51L, LocalDate.of(2026, 12, 28), "11:30 AM"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("changed concurrently");
    }

    @Test
    void med02_updateAppointmentStatusLocksDoctorBeforeAppointmentAndRejectsConcurrentDoctorChange() {
        AppointmentRepository apptRepo = mock(AppointmentRepository.class);
        DoctorRepository doctorRepo = mock(DoctorRepository.class);
        Doctor doc = doctor(2L, "Dr. Two", true, true, DoctorRole.DOCTOR, false);
        Appointment pending = booked(60L, LocalDate.of(2026, 12, 27), "10:00 AM", 2L, "Dr. Two");
        pending.setStatus("PENDING_PAYMENT");

        when(apptRepo.findById(60L)).thenReturn(Optional.of(pending));
        when(doctorRepo.findByIdForUpdate(2L)).thenReturn(Optional.of(doc));
        when(apptRepo.findByIdForUpdate(60L)).thenReturn(Optional.of(pending));
        when(apptRepo.existsActiveBookingForSlotExcludingId(eq(2L), any(), any(), anyList(), eq(60L)))
                .thenReturn(false);
        when(apptRepo.save(any())).thenAnswer(inv -> inv.getArgument(0));

        AppointmentService apptService;
        try {
            var ctor = AppointmentService.class.getDeclaredConstructor(
                    AppointmentRepository.class, EmailService.class, WhatsAppService.class,
                    MeetingService.class, MeetingAccessService.class, DoctorRepository.class,
                    PlatformTransactionManager.class, Clock.class);
            ctor.setAccessible(true);
            apptService = ctor.newInstance(
                    apptRepo, mock(EmailService.class), mock(WhatsAppService.class),
                    mock(MeetingService.class), mock(MeetingAccessService.class),
                    doctorRepo, txManager(), FIXED_CLOCK);
        } catch (Exception ex) {
            throw new RuntimeException(ex);
        }

        apptService.updateAppointmentStatus(60L, "BOOKED");

        InOrder order = inOrder(doctorRepo, apptRepo);
        order.verify(doctorRepo).findByIdForUpdate(2L);
        order.verify(apptRepo).findByIdForUpdate(60L);

        // Concurrent doctor reassignment during status transition -> 409 conflict (no speculative retry).
        Appointment stalePending = booked(61L, LocalDate.of(2026, 12, 27), "10:00 AM", 2L, "Dr. Two");
        stalePending.setStatus("PENDING_PAYMENT");
        Appointment reassignedPending = booked(61L, LocalDate.of(2026, 12, 27), "10:00 AM", 9L, "Dr. Nine");
        reassignedPending.setStatus("PENDING_PAYMENT");
        when(apptRepo.findById(61L)).thenReturn(Optional.of(stalePending));
        when(apptRepo.findByIdForUpdate(61L)).thenReturn(Optional.of(reassignedPending));
        assertThatThrownBy(() -> apptService.updateAppointmentStatus(61L, "BOOKED"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("changed concurrently");
    }

    @Test
    void med02_lockFailuresMapTo409AcrossHandlersAndControllers() throws Exception {
        ValidationExceptionHandler handler = new ValidationExceptionHandler();
        assertThat(handler.handleLockFailure(new PessimisticLockingFailureException("deadlock")).getStatusCode().value())
                .isEqualTo(409);
        assertThat(handler.handleLockFailure(new CannotAcquireLockException("timeout")).getStatusCode().value())
                .isEqualTo(409);

        AppointmentReassignmentService reassignSvc = mock(AppointmentReassignmentService.class);
        when(reassignSvc.reassignAppointment(eq(7L), any(), any()))
                .thenThrow(new CannotAcquireLockException("40P01"));
        MockMvc mvc = MockMvcBuilders.standaloneSetup(new DoctorReassignmentController(reassignSvc)).build();
        mvc.perform(post("/api/admin/consultations/appointments/7/reassign")
                        .contentType(MediaType.APPLICATION_JSON).content("{\"targetDoctorId\":2}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.error").value("REASSIGNMENT_CONFLICT"));

        MeetingService meetingSvc = mock(MeetingService.class);
        AppointmentService apptSvc = mock(AppointmentService.class);
        MeetingAccessService accessSvc = mock(MeetingAccessService.class);
        Appointment a = booked(8L, LocalDate.of(2026, 12, 27), "10:00 AM", 2L, "Dr. Two");
        when(apptSvc.getAppointmentById(8L)).thenReturn(a);
        when(accessSvc.isAuthenticatedOwnerOrAdmin(a)).thenReturn(true);
        when(meetingSvc.rescheduleMeeting(eq(8L), any(), any()))
                .thenThrow(new PessimisticLockingFailureException("lock"));
        MockMvc meetingMvc = MockMvcBuilders.standaloneSetup(new MeetingController(apptSvc, accessSvc, meetingSvc)).build();
        meetingMvc.perform(put("/api/appointments/8/reschedule")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"appointmentDate\":\"2026-12-28\",\"slot\":\"11:00 AM\"}"))
                .andExpect(status().isConflict());
    }

    // -------------------------------------------------------------------------
    // P3513-MED-03: V11 forward-only consistency guard
    // -------------------------------------------------------------------------

    @Test
    void med03_v11EnforcesBidirectionalInvariantWithoutPiiOrMutations() throws Exception {
        String sql = Files.readString(
                Path.of("src/main/resources/db/migration/V11__admin_role_consistency_guard.sql"),
                StandardCharsets.UTF_8);

        assertThat(sql).contains("chk_doctors_admin_role_consistency");
        assertThat(sql).contains("COALESCE(is_admin, FALSE) =");
        assertThat(sql).contains("(COALESCE(role, '') = 'ADMIN')");
        assertThat(sql).contains("is_admin = TRUE without role = ADMIN");
        assertThat(sql).contains("role = ADMIN with is_admin <> TRUE");
        assertThat(sql).contains("multiple doctor rows have is_admin = TRUE");
        assertThat(sql).contains("string_agg(id::TEXT");
        String executableSql = sql.lines()
                .filter(line -> !line.stripLeading().startsWith("--"))
                .reduce("", (a, b) -> a + "\n" + b);
        assertThat(executableSql.toUpperCase()).doesNotContain("SRAVANTHI");
        assertThat(executableSql.toUpperCase()).doesNotContain("UPDATE PUBLIC.DOCTORS");
        assertThat(executableSql.toUpperCase()).doesNotContain("EMAIL");
        assertThat(executableSql).doesNotContain("@");
    }

    // -------------------------------------------------------------------------
    // P3513-MED-04 & P3513-LOW-01 & P3513-LOW-02: Per-channel, snapshots, stale guard
    // -------------------------------------------------------------------------

    @Test
    void med04_deriveAggregateNotifyStatusHandlesEveryChannelCombination() {
        assertThat(AppointmentReassignmentService.deriveAggregateNotifyStatus("SENT", "SENT")).isEqualTo("SENT");
        assertThat(AppointmentReassignmentService.deriveAggregateNotifyStatus("SENT", "FAILED")).isEqualTo("PARTIAL_FAILURE");
        assertThat(AppointmentReassignmentService.deriveAggregateNotifyStatus("FAILED", "SENT")).isEqualTo("PARTIAL_FAILURE");
        assertThat(AppointmentReassignmentService.deriveAggregateNotifyStatus("FAILED", "FAILED")).isEqualTo("FAILED");
        assertThat(AppointmentReassignmentService.deriveAggregateNotifyStatus("NOT_APPLICABLE", "NOT_APPLICABLE")).isEqualTo("SKIPPED");
        assertThat(AppointmentReassignmentService.deriveAggregateNotifyStatus("SKIPPED", "SKIPPED")).isEqualTo("SKIPPED");
        assertThat(AppointmentReassignmentService.deriveAggregateNotifyStatus("SENT", "NOT_APPLICABLE")).isEqualTo("SENT");
        assertThat(AppointmentReassignmentService.deriveAggregateNotifyStatus("FAILED", "NOT_APPLICABLE")).isEqualTo("FAILED");
    }

    @Test
    void med04_low01_low02_tracksPartialFailureSnapshotsAndRejectsStaleExpectedDoctor() {
        AppointmentRepository apptRepo = mock(AppointmentRepository.class);
        DoctorRepository doctorRepo = mock(DoctorRepository.class);
        AppointmentReassignmentRepository auditRepo = mock(AppointmentReassignmentRepository.class);
        EmailService email = mock(EmailService.class);
        WhatsAppService wa = mock(WhatsAppService.class);

        Doctor target = doctor(10L, "Dr. Target New", true, true, DoctorRole.DOCTOR, false);
        target.setEmail("target@example.invalid");
        target.setPhone("9000000010");

        Appointment appt = booked(90L, LocalDate.of(2026, 12, 27), "12:00 PM", 2L, "Dr. Former Old");
        appt.setEmail("patient@example.invalid");
        appt.setPhone("9000000090");

        AtomicLong ids = new AtomicLong(1);
        AtomicReference<AppointmentReassignment> savedAudit = new AtomicReference<>();
        when(doctorRepo.findByIdForUpdate(10L)).thenReturn(Optional.of(target));
        when(apptRepo.findByIdForUpdate(90L)).thenReturn(Optional.of(appt));
        when(apptRepo.existsActiveBookingForSlotExcludingId(eq(10L), any(), eq("12:00 PM"), anyList(), eq(90L)))
                .thenReturn(false);
        when(apptRepo.save(any())).thenAnswer(inv -> inv.getArgument(0));
        when(auditRepo.save(any())).thenAnswer(inv -> {
            AppointmentReassignment a = inv.getArgument(0);
            if (a.getId() == null) {
                a.setId(ids.getAndIncrement());
            }
            savedAudit.set(a);
            return a;
        });
        when(auditRepo.findById(anyLong())).thenAnswer(inv -> Optional.ofNullable(savedAudit.get()));

        // Patient: email SENT, WhatsApp FAILED -> PARTIAL_FAILURE!
        // Doctor:  email FAILED, WhatsApp SENT -> PARTIAL_FAILURE!
        when(email.sendAppointmentReassignedPatient(any(), any())).thenReturn(true);
        when(wa.sendAppointmentReassignedPatient(any(), any())).thenReturn(false);
        when(email.sendAppointmentReassignedDoctor(any(), any())).thenReturn(false);
        when(wa.sendAppointmentReassignedDoctor(any(), any())).thenReturn(true);

        AppointmentReassignmentService svc = newReassignmentService(
                apptRepo, doctorRepo, auditRepo, mock(MeetingService.class), email, wa);

        // Stale expectedPreviousDoctorId (999 != 2) must fail with conflict.
        ReassignAppointmentRequestDTO staleReq = new ReassignAppointmentRequestDTO();
        staleReq.setTargetDoctorId(10L);
        staleReq.setExpectedPreviousDoctorId(999L);
        assertThatThrownBy(() -> svc.reassignAppointment(90L, staleReq, "admin_settings"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("changed concurrently");
        verify(auditRepo, never()).save(any());

        // Matching expectedPreviousDoctorId succeeds, captures name snapshots & per-channel statuses.
        ReassignAppointmentRequestDTO okReq = new ReassignAppointmentRequestDTO();
        okReq.setTargetDoctorId(10L);
        okReq.setExpectedPreviousDoctorId(2L);
        okReq.setReason("Leave cover");

        ReassignmentResultDTO res = svc.reassignAppointment(90L, okReq, "admin_settings");
        assertThat(res.getPreviousDoctorName()).isEqualTo("Dr. Former Old");
        assertThat(res.getNewDoctorName()).isEqualTo("Dr. Target New");
        assertThat(res.getPatientEmailNotifyStatus()).isEqualTo("SENT");
        assertThat(res.getPatientWhatsappNotifyStatus()).isEqualTo("FAILED");
        assertThat(res.getPatientNotifyStatus()).isEqualTo("PARTIAL_FAILURE");
        assertThat(res.getDoctorEmailNotifyStatus()).isEqualTo("FAILED");
        assertThat(res.getDoctorWhatsappNotifyStatus()).isEqualTo("SENT");
        assertThat(res.getDoctorNotifyStatus()).isEqualTo("PARTIAL_FAILURE");
        assertThat(savedAudit.get().getPreviousDoctorName()).isEqualTo("Dr. Former Old");
        assertThat(savedAudit.get().getNewDoctorName()).isEqualTo("Dr. Target New");
    }

    @Test
    void low02_controllerNormalizesLegacyAdminStampBeforeRecordingActor() throws Exception {
        AppointmentReassignmentService svc = mock(AppointmentReassignmentService.class);
        when(svc.reassignAppointment(eq(5L), any(), eq("admin_settings")))
                .thenReturn(ReassignmentResultDTO.builder().auditId(1L).outcome("LEFT_FOR_ADMIN").build());
        MockMvc mvc = MockMvcBuilders.standaloneSetup(new DoctorReassignmentController(svc)).build();

        Authentication legacyAuth = new UsernamePasswordAuthenticationToken(
                "admin:opaque-hmac-stamp", null, List.of(new SimpleGrantedAuthority("ROLE_ADMIN")));
        mvc.perform(post("/api/admin/consultations/appointments/5/reassign")
                        .principal(legacyAuth)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"leaveForAdmin\":true}"))
                .andExpect(status().isOk());
        verify(svc).reassignAppointment(eq(5L), any(), eq("admin_settings"));
    }

    @Test
    void med04_v12DefinesPerChannelColumnsPartialFailureAndNullableSnapshots() throws Exception {
        String sql = Files.readString(
                Path.of("src/main/resources/db/migration/V12__reassignment_channel_notifications.sql"),
                StandardCharsets.UTF_8);
        assertThat(sql).contains("patient_email_notify_status");
        assertThat(sql).contains("patient_whatsapp_notify_status");
        assertThat(sql).contains("doctor_email_notify_status");
        assertThat(sql).contains("doctor_whatsapp_notify_status");
        assertThat(sql).contains("previous_doctor_name");
        assertThat(sql).contains("new_doctor_name");
        assertThat(sql).contains("PARTIAL_FAILURE");
        assertThat(sql).contains("NOT_APPLICABLE");
    }

    // -------------------------------------------------------------------------
    // Helpers
    // -------------------------------------------------------------------------

    private PlatformTransactionManager txManager() {
        return new PlatformTransactionManager() {
            @Override
            public TransactionStatus getTransaction(TransactionDefinition def) {
                return new SimpleTransactionStatus();
            }

            @Override
            public void commit(TransactionStatus status) {}

            @Override
            public void rollback(TransactionStatus status) {}
        };
    }

    private AppointmentReassignmentService newReassignmentService(
            AppointmentRepository apptRepo,
            DoctorRepository doctorRepo,
            AppointmentReassignmentRepository auditRepo,
            MeetingService meetingService,
            EmailService emailService,
            WhatsAppService whatsAppService) {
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
                    apptRepo, doctorRepo, auditRepo, meetingService, emailService, whatsAppService, txManager(), FIXED_CLOCK);
        } catch (Exception ex) {
            throw new RuntimeException(ex);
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

    private Appointment booked(Long id, LocalDate date, String slot, Long doctorId, String doctorName) {
        Appointment a = new Appointment();
        a.setId(id);
        a.setAppointmentId("KC-SYNTH-" + id);
        a.setStatus("BOOKED");
        a.setAppointmentDate(date);
        a.setSlot(slot);
        a.setDoctorId(doctorId);
        a.setDoctorName(doctorName);
        a.setGoogleEventId("evt-" + id);
        a.setFullName("Synthetic Patient");
        return a;
    }
}
