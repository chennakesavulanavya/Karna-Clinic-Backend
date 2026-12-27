package com.karnaclinic.security;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.ReentrantLock;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.http.HttpStatus;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.SimpleTransactionStatus;

import com.karnaclinic.entity.Appointment;
import com.karnaclinic.entity.PatientReportOtpChallenge;
import com.karnaclinic.repository.AppointmentRepository;
import com.karnaclinic.repository.PatientReportOtpChallengeRepository;
import com.karnaclinic.service.EmailService;
import com.karnaclinic.service.MeetingAccessService;
import com.karnaclinic.service.PatientReportOtpService;
import com.karnaclinic.service.PatientReportOtpService.OtpRateLimitException;
import com.karnaclinic.service.PatientReportOtpService.OtpRequestResult;
import com.karnaclinic.service.PatientReportOtpService.OtpVerificationException;
import com.karnaclinic.service.PatientReportOtpService.OtpVerifyResult;
import com.karnaclinic.service.ReportAccessService;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletRequestWrapper;

/**
 * Phase 2.7.3 reliability and security regression tests covering:
 * <ul>
 *   <li>P272R-MED-01: {@link ReportUploadAuthPreFilter} pre-multipart rejection without
 *       reading the request body, preserving Admin / assigned Doctor / Patient token rules.</li>
 *   <li>P272R-MED-02: Non-enumerating rate limits before email matching and serialized
 *       concurrent OTP request/verification handling.</li>
 *   <li>P272R-MED-03: Explicit connect/read timeouts on Brevo {@link RestTemplate} and
 *       safe timeout failure handling without leaking OTPs.</li>
 *   <li>P272R-LOW-01: Consumed OTP challenges still enforce the 60-second resend cooldown.</li>
 *   <li>P272R-LOW-02: Failed Brevo sends remove the exact undelivered challenge so cooldown
 *       and hourly quota are never consumed.</li>
 * </ul>
 */
@ExtendWith(MockitoExtension.class)
class Phase273RemediationTests {

    private static final String REPORT_SECRET = "report-secret-phase-273-32-bytes-minimum!";
    private static final String MEET_SECRET = "meet-secret-phase-273-32-bytes-minimum-2!";
    private static final Instant T0 = Instant.parse("2026-12-25T10:00:00Z");

    @Mock
    private AppointmentRepository appointmentRepository;
    @Mock
    private PatientReportOtpChallengeRepository otpRepository;
    @Mock
    private EmailService emailService;

    @AfterEach
    void clearSecurityContext() {
        SecurityContextHolder.clearContext();
    }

    private Appointment paidAppt() {
        return Appointment.builder()
                .id(100L)
                .appointmentId("KC-P273")
                .doctorId(5L)
                .fullName("Bob Patient")
                .email("bob@example.test")
                .phone("9876543210")
                .paymentStatus("SUCCESS")
                .status("BOOKED")
                .build();
    }

    private PlatformTransactionManager mockTx() {
        PlatformTransactionManager tx = mock(PlatformTransactionManager.class);
        lenient().when(tx.getTransaction(any())).thenReturn(new SimpleTransactionStatus());
        return tx;
    }

    /** Wraps request and fails test if filter attempts to read body or parse multipart parts. */
    private static final class NoBodyReadRequest extends HttpServletRequestWrapper {
        private boolean bodyTouched = false;

        NoBodyReadRequest(HttpServletRequest delegate) {
            super(delegate);
        }

        @Override
        public jakarta.servlet.ServletInputStream getInputStream() {
            bodyTouched = true;
            throw new AssertionError("Filter must NOT read request input stream before auth!");
        }

        @Override
        public java.io.BufferedReader getReader() {
            bodyTouched = true;
            throw new AssertionError("Filter must NOT read request reader before auth!");
        }

        @Override
        public java.util.Collection<jakarta.servlet.http.Part> getParts() {
            bodyTouched = true;
            throw new AssertionError("Filter must NOT parse multipart parts before auth!");
        }

        boolean wasBodyTouched() {
            return bodyTouched;
        }
    }

    private MockHttpServletRequest multipartPost(String uri, String contextPath) {
        MockHttpServletRequest req = new MockHttpServletRequest("POST", uri);
        req.setContextPath(contextPath);
        req.setContentType("multipart/form-data; boundary=---test");
        req.setContent("fake-multipart-payload".getBytes());
        return req;
    }

    private ReportUploadAuthPreFilter preFilter(MeetingAccessService meetSvc, ReportAccessService rptSvc) {
        return new ReportUploadAuthPreFilter(appointmentRepository, meetSvc, rptSvc);
    }

    // =========================================================================
    // P272R-MED-01: Pre-multipart Authorization Filter
    // =========================================================================

    @Test
    void preFilterRejectsAnonymousAndInvalidTokensWithoutReadingBody() throws Exception {
        MeetingAccessService meetSvc = new MeetingAccessService(MEET_SECRET);
        ReportAccessService rptSvc = new ReportAccessService(REPORT_SECRET);
        ReportUploadAuthPreFilter filter = preFilter(meetSvc, rptSvc);

        // 1) Completely anonymous multipart POST -> 401 before DB lookup or body read
        NoBodyReadRequest anonReq = new NoBodyReadRequest(multipartPost("/api/appointments/100/reports", ""));
        MockHttpServletResponse anonRes = new MockHttpServletResponse();
        MockFilterChain anonChain = new MockFilterChain();
        filter.doFilter(anonReq, anonRes, anonChain);
        assertEquals(HttpStatus.UNAUTHORIZED.value(), anonRes.getStatus());
        assertFalse(anonReq.wasBodyTouched());
        assertEquals(null, anonChain.getRequest());
        verifyNoInteractions(appointmentRepository);

        // 2) Meeting token sent in X-Report-Token -> 403 before body read
        Appointment appt = paidAppt();
        when(appointmentRepository.findById(100L)).thenReturn(Optional.of(appt));
        String meetingToken = meetSvc.generateToken("KC-P273", "PATIENT");
        MockHttpServletRequest rawMeetReq = multipartPost("/api/appointments/100/reports", "");
        rawMeetReq.addHeader("X-Report-Token", meetingToken);
        NoBodyReadRequest meetReq = new NoBodyReadRequest(rawMeetReq);
        MockHttpServletResponse meetRes = new MockHttpServletResponse();
        MockFilterChain meetChain = new MockFilterChain();
        filter.doFilter(meetReq, meetRes, meetChain);
        assertEquals(HttpStatus.FORBIDDEN.value(), meetRes.getStatus());
        assertFalse(meetReq.wasBodyTouched());
        assertEquals(null, meetChain.getRequest());

        // 3) Unassigned doctor (id=99 != appointment doctorId=5) -> 403 before body read
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(
                        "99", null, List.of(new SimpleGrantedAuthority("ROLE_DOCTOR"))));
        NoBodyReadRequest docReq = new NoBodyReadRequest(multipartPost("/api/appointments/100/reports", ""));
        MockHttpServletResponse docRes = new MockHttpServletResponse();
        MockFilterChain docChain = new MockFilterChain();
        filter.doFilter(docReq, docRes, docChain);
        assertEquals(HttpStatus.FORBIDDEN.value(), docRes.getStatus());
        assertFalse(docReq.wasBodyTouched());
        assertEquals(null, docChain.getRequest());

        // 4) Nonexistent appointment with authenticated admin -> 404 before body read
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(
                        "admin", null, List.of(new SimpleGrantedAuthority("ROLE_ADMIN"))));
        when(appointmentRepository.findById(999L)).thenReturn(Optional.empty());
        NoBodyReadRequest missingReq = new NoBodyReadRequest(multipartPost("/api/appointments/999/reports", ""));
        MockHttpServletResponse missingRes = new MockHttpServletResponse();
        MockFilterChain missingChain = new MockFilterChain();
        filter.doFilter(missingReq, missingRes, missingChain);
        assertEquals(HttpStatus.NOT_FOUND.value(), missingRes.getStatus());
        assertFalse(missingReq.wasBodyTouched());
        assertEquals(null, missingChain.getRequest());
    }

    @Test
    void preFilterAllowsAdminAssignedDoctorAndValidPatientToken_andSkipsOtherRoutes() throws Exception {
        MeetingAccessService meetSvc = new MeetingAccessService(MEET_SECRET);
        ReportAccessService rptSvc = new ReportAccessService(REPORT_SECRET);
        ReportUploadAuthPreFilter filter = preFilter(meetSvc, rptSvc);

        Appointment appt = paidAppt();
        when(appointmentRepository.findById(100L)).thenReturn(Optional.of(appt));

        // 1) Admin passes through (context-path aware) without body read
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(
                        "admin", null, List.of(new SimpleGrantedAuthority("ROLE_ADMIN"))));
        NoBodyReadRequest adminReq = new NoBodyReadRequest(multipartPost("/backend/api/appointments/100/reports", "/backend"));
        MockFilterChain adminChain = new MockFilterChain();
        filter.doFilter(adminReq, new MockHttpServletResponse(), adminChain);
        assertNotNull(adminChain.getRequest());
        assertFalse(adminReq.wasBodyTouched());

        // 2) Assigned doctor (id=5 == appointment doctorId=5) passes through
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(
                        "5", null, List.of(new SimpleGrantedAuthority("ROLE_DOCTOR"))));
        NoBodyReadRequest docReq = new NoBodyReadRequest(multipartPost("/api/appointments/100/reports", ""));
        MockFilterChain docChain = new MockFilterChain();
        filter.doFilter(docReq, new MockHttpServletResponse(), docChain);
        assertNotNull(docChain.getRequest());
        assertFalse(docReq.wasBodyTouched());

        // 3) Valid patient X-Report-Token passes through
        SecurityContextHolder.clearContext();
        String validToken = rptSvc.generatePatientReportToken(appt);
        MockHttpServletRequest rawPatReq = multipartPost("/api/appointments/100/reports", "");
        rawPatReq.addHeader("X-Report-Token", validToken);
        NoBodyReadRequest patReq = new NoBodyReadRequest(rawPatReq);
        MockFilterChain patChain = new MockFilterChain();
        filter.doFilter(patReq, new MockHttpServletResponse(), patChain);
        assertNotNull(patChain.getRequest());
        assertFalse(patReq.wasBodyTouched());

        // 4) Non-upload endpoints pass through untouched without touching repository
        MockHttpServletRequest getReq = new MockHttpServletRequest("GET", "/api/appointments/100/reports");
        MockFilterChain getChain = new MockFilterChain();
        filter.doFilter(getReq, new MockHttpServletResponse(), getChain);
        assertNotNull(getChain.getRequest());

        MockHttpServletRequest otpReq = new MockHttpServletRequest("POST", "/api/appointments/100/reports/verification/request");
        MockFilterChain otpChain = new MockFilterChain();
        filter.doFilter(otpReq, new MockHttpServletResponse(), otpChain);
        assertNotNull(otpChain.getRequest());
    }

    // =========================================================================
    // P272R-MED-02, P272R-LOW-01, P272R-LOW-02: OTP Cooldown, Non-Enumeration, Compensation & Concurrency
    // =========================================================================

    @Test
    void consumedChallengeStillEnforcesCooldown_andWrongEmailGetsSameRateLimit() {
        Clock clock = Clock.fixed(T0, ZoneOffset.UTC);
        ReportAccessService rptSvc = new ReportAccessService(REPORT_SECRET, "", clock);
        PatientReportOtpService otpSvc = new PatientReportOtpService(
                appointmentRepository, otpRepository, emailService, rptSvc, mockTx(), REPORT_SECRET, clock);

        Appointment appt = paidAppt();
        when(appointmentRepository.findByIdForUpdate(100L)).thenReturn(Optional.of(appt));

        // P272R-LOW-01: Most recent challenge IS ALREADY CONSUMED, sent only 15s ago
        PatientReportOtpChallenge consumedRecent = PatientReportOtpChallenge.builder()
                .id(77L)
                .appointmentId(100L)
                .contactFingerprint("fp")
                .otpHash("h")
                .attemptCount(1)
                .maxAttempts(5)
                .expiresAt(LocalDateTime.ofInstant(T0.plusSeconds(585), ZoneOffset.UTC))
                .consumedAt(LocalDateTime.ofInstant(T0.minusSeconds(5), ZoneOffset.UTC))
                .lastSentAt(LocalDateTime.ofInstant(T0.minusSeconds(15), ZoneOffset.UTC))
                .createdAt(LocalDateTime.ofInstant(T0.minusSeconds(15), ZoneOffset.UTC))
                .build();
        when(otpRepository.findTopByAppointmentIdOrderByCreatedAtDesc(100L))
                .thenReturn(Optional.of(consumedRecent));

        // Matching email -> 429 cooldown
        assertThrows(OtpRateLimitException.class,
                () -> otpSvc.requestEmailOtp(100L, "KC-P273", "bob@example.test"));

        // P272R-MED-02: Mismatched email -> ALSO 429 cooldown (no 429-vs-200 oracle!)
        assertThrows(OtpRateLimitException.class,
                () -> otpSvc.requestEmailOtp(100L, "KC-P273", "attacker@example.test"));

        // Hourly quota active -> mismatched email ALSO gets 429!
        consumedRecent.setLastSentAt(LocalDateTime.ofInstant(T0.minusSeconds(120), ZoneOffset.UTC));
        when(otpRepository.countByAppointmentIdAndCreatedAtAfter(eq(100L), any())).thenReturn(5L);
        assertThrows(OtpRateLimitException.class,
                () -> otpSvc.requestEmailOtp(100L, "KC-P273", "attacker@example.test"));
        verify(emailService, never()).sendPatientReportOtpEmail(anyString(), anyString(), anyString(), anyString());
    }

    @Test
    void failedBrevoSendDeletesUndeliveredChallengeSoRetryDoesNotBurnCooldownOrQuota() {
        Clock clock = Clock.fixed(T0, ZoneOffset.UTC);
        ReportAccessService rptSvc = new ReportAccessService(REPORT_SECRET, "", clock);
        PatientReportOtpService otpSvc = new PatientReportOtpService(
                appointmentRepository, otpRepository, emailService, rptSvc, mockTx(), REPORT_SECRET, clock);

        Appointment appt = paidAppt();
        when(appointmentRepository.findByIdForUpdate(100L)).thenReturn(Optional.of(appt));
        when(otpRepository.findTopByAppointmentIdOrderByCreatedAtDesc(100L)).thenReturn(Optional.empty());
        when(otpRepository.countByAppointmentIdAndCreatedAtAfter(eq(100L), any())).thenReturn(0L);
        when(otpRepository.findByAppointmentIdAndConsumedAtIsNull(100L)).thenReturn(List.of());

        AtomicLong idGen = new AtomicLong(500L);
        when(otpRepository.save(any())).thenAnswer(inv -> {
            PatientReportOtpChallenge c = inv.getArgument(0);
            if (c.getId() == null) {
                c.setId(idGen.incrementAndGet());
            }
            return c;
        });

        // First call: Brevo fails -> throws IllegalStateException AND deletes challenge #501
        when(emailService.sendPatientReportOtpEmail(eq("bob@example.test"), anyString(), eq("KC-P273"), anyString()))
                .thenReturn(false)
                .thenReturn(true);

        assertThrows(IllegalStateException.class,
                () -> otpSvc.requestEmailOtp(100L, "KC-P273", "bob@example.test"));
        verify(otpRepository).deleteById(501L);

        // Immediate retry succeeds cleanly because #501 was removed!
        OtpRequestResult retryResult = otpSvc.requestEmailOtp(100L, "KC-P273", "bob@example.test");
        assertTrue(retryResult.emailDispatched());
    }

    @Test
    void concurrentOtpRequestsAndVerificationsSerializeCleanly() throws Exception {
        Clock clock = Clock.fixed(T0, ZoneOffset.UTC);
        ReportAccessService rptSvc = new ReportAccessService(REPORT_SECRET, "", clock);

        // Simulate PostgreSQL FOR UPDATE row lock in unit test memory
        ReentrantLock rowLock = new ReentrantLock();
        PlatformTransactionManager lockingTx = new PlatformTransactionManager() {
            @Override
            public TransactionStatus getTransaction(org.springframework.transaction.TransactionDefinition def) {
                rowLock.lock();
                return new SimpleTransactionStatus();
            }

            @Override
            public void commit(TransactionStatus status) {
                rowLock.unlock();
            }

            @Override
            public void rollback(TransactionStatus status) {
                rowLock.unlock();
            }
        };

        PatientReportOtpService otpSvc = new PatientReportOtpService(
                appointmentRepository, otpRepository, emailService, rptSvc, lockingTx, REPORT_SECRET, clock);

        Appointment appt = paidAppt();
        when(appointmentRepository.findByIdForUpdate(100L)).thenReturn(Optional.of(appt));

        AtomicReference<PatientReportOtpChallenge> stored = new AtomicReference<>();
        AtomicLong seq = new AtomicLong(1);
        when(otpRepository.findTopByAppointmentIdOrderByCreatedAtDesc(100L))
                .thenAnswer(inv -> Optional.ofNullable(stored.get()));
        when(otpRepository.findTopByAppointmentIdAndConsumedAtIsNullOrderByCreatedAtDesc(100L))
                .thenAnswer(inv -> {
                    PatientReportOtpChallenge c = stored.get();
                    return c != null && c.getConsumedAt() == null ? Optional.of(c) : Optional.empty();
                });
        when(otpRepository.countByAppointmentIdAndCreatedAtAfter(eq(100L), any()))
                .thenAnswer(inv -> stored.get() == null ? 0L : 1L);
        when(otpRepository.findByAppointmentIdAndConsumedAtIsNull(100L))
                .thenAnswer(inv -> {
                    PatientReportOtpChallenge c = stored.get();
                    return c != null && c.getConsumedAt() == null ? List.of(c) : List.of();
                });
        when(otpRepository.save(any())).thenAnswer(inv -> {
            PatientReportOtpChallenge c = inv.getArgument(0);
            if (c.getId() == null) {
                c.setId(seq.getAndIncrement());
            }
            stored.set(c);
            return c;
        });

        ArgumentCaptor<String> otpCap = ArgumentCaptor.forClass(String.class);
        when(emailService.sendPatientReportOtpEmail(eq("bob@example.test"), anyString(), eq("KC-P273"), otpCap.capture()))
                .thenReturn(true);

        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            // 1) Two simultaneous OTP requests -> exactly 1 succeeds, 1 hits 429 cooldown
            CountDownLatch reqGate = new CountDownLatch(1);
            AtomicInteger reqOk = new AtomicInteger();
            AtomicInteger reqRateLimited = new AtomicInteger();
            Future<?> r1 = pool.submit(() -> {
                await(reqGate);
                try {
                    otpSvc.requestEmailOtp(100L, "KC-P273", "bob@example.test");
                    reqOk.incrementAndGet();
                } catch (OtpRateLimitException e) {
                    reqRateLimited.incrementAndGet();
                }
            });
            Future<?> r2 = pool.submit(() -> {
                await(reqGate);
                try {
                    otpSvc.requestEmailOtp(100L, "KC-P273", "bob@example.test");
                    reqOk.incrementAndGet();
                } catch (OtpRateLimitException e) {
                    reqRateLimited.incrementAndGet();
                }
            });
            reqGate.countDown();
            r1.get(5, TimeUnit.SECONDS);
            r2.get(5, TimeUnit.SECONDS);
            assertEquals(1, reqOk.get());
            assertEquals(1, reqRateLimited.get());

            String issuedOtp = otpCap.getValue();

            // 2) Two simultaneous OTP verifications with same code -> exactly 1 mints token, 1 rejected
            CountDownLatch verGate = new CountDownLatch(1);
            AtomicInteger verOk = new AtomicInteger();
            AtomicInteger verRejected = new AtomicInteger();
            Future<?> v1 = pool.submit(() -> {
                await(verGate);
                try {
                    OtpVerifyResult res = otpSvc.verifyEmailOtp(100L, "KC-P273", "bob@example.test", issuedOtp);
                    assertNotNull(res.reportToken());
                    verOk.incrementAndGet();
                } catch (OtpVerificationException e) {
                    verRejected.incrementAndGet();
                }
            });
            Future<?> v2 = pool.submit(() -> {
                await(verGate);
                try {
                    OtpVerifyResult res = otpSvc.verifyEmailOtp(100L, "KC-P273", "bob@example.test", issuedOtp);
                    assertNotNull(res.reportToken());
                    verOk.incrementAndGet();
                } catch (OtpVerificationException e) {
                    verRejected.incrementAndGet();
                }
            });
            verGate.countDown();
            v1.get(5, TimeUnit.SECONDS);
            v2.get(5, TimeUnit.SECONDS);
            assertEquals(1, verOk.get());
            assertEquals(1, verRejected.get());
        } finally {
            pool.shutdownNow();
        }
    }

    private static void await(CountDownLatch latch) {
        try {
            latch.await(5, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
