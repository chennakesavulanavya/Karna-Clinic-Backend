package com.karnaclinic.security;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Collection;
import java.util.List;
import java.util.Optional;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.SimpleTransactionStatus;

import com.karnaclinic.controller.MedicalReportController;
import com.karnaclinic.entity.Appointment;
import com.karnaclinic.repository.AppointmentReportRepository;
import com.karnaclinic.repository.AppointmentRepository;
import com.karnaclinic.service.FileValidationService;
import com.karnaclinic.service.MedicalReportService;
import com.karnaclinic.service.MeetingAccessService;
import com.karnaclinic.service.ReportAccessService;
import com.karnaclinic.service.SupabaseStorageService;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletRequestWrapper;
import jakarta.servlet.http.Part;

/**
 * Phase 2.7.3.1 targeted security tests covering:
 * <ul>
 *   <li>Finding 1: Complete pre-multipart route coverage across numeric IDs, non-numeric IDs,
 *       encoded path variants, matrix parameters, duplicate slashes, trailing slashes, and
 *       context paths — verifying zero body/stream/reader/parts access prior to auth.</li>
 *   <li>Finding 2: Identical status codes, content types, and error messages across unknown
 *       vs. existing appointments for missing, invalid, expired, malformed, and meeting tokens,
 *       plus unassigned doctors, while preserving valid admin/doctor/patient access.</li>
 * </ul>
 *
 * <p><b>Scope note:</b> These are isolated JUnit/Mockito/MockHttpServletRequest tests; they
 * do not replace full Tomcat servlet-container or live PostgreSQL integration testing.</p>
 */
@ExtendWith(MockitoExtension.class)
class Phase2731TargetedSecurityTests {

    private static final String REPORT_SECRET = "report-secret-phase-2731-32-bytes-minimum!";
    private static final String MEET_SECRET = "meet-secret-phase-2731-32-bytes-minimum-2!";
    private static final Instant T0 = Instant.parse("2026-12-25T10:30:00Z");

    @Mock
    private AppointmentRepository appointmentRepository;
    @Mock
    private AppointmentReportRepository reportRepository;
    @Mock
    private SupabaseStorageService storageService;

    @AfterEach
    void clearSecurityContext() {
        SecurityContextHolder.clearContext();
    }

    private Appointment existingAppt() {
        return Appointment.builder()
                .id(100L)
                .appointmentId("KC-ENUM100")
                .doctorId(5L)
                .fullName("Jane Sensitive")
                .email("jane@example.test")
                .phone("9876500000")
                .paymentStatus("SUCCESS")
                .status("BOOKED")
                .build();
    }

    private ReportUploadAuthPreFilter preFilter(Clock clock) {
        return new ReportUploadAuthPreFilter(
                appointmentRepository,
                new MeetingAccessService(MEET_SECRET),
                new ReportAccessService(REPORT_SECRET, "", clock));
    }

    private MedicalReportController reportController(Clock clock) {
        PlatformTransactionManager tx = mock(PlatformTransactionManager.class);
        lenient().when(tx.getTransaction(org.mockito.ArgumentMatchers.any()))
                .thenReturn(new SimpleTransactionStatus());
        MedicalReportService svc = new MedicalReportService(
                appointmentRepository,
                reportRepository,
                new FileValidationService(),
                storageService,
                new MeetingAccessService(MEET_SECRET),
                new ReportAccessService(REPORT_SECRET, "", clock),
                tx,
                clock);
        return new MedicalReportController(svc);
    }

    /** Fails immediately if the filter touches input stream, reader, or multipart parts. */
    private static final class StrictNoBodyRequest extends HttpServletRequestWrapper {
        private boolean touched = false;

        StrictNoBodyRequest(HttpServletRequest delegate) {
            super(delegate);
        }

        @Override
        public jakarta.servlet.ServletInputStream getInputStream() {
            touched = true;
            throw new AssertionError("Body inputStream accessed before authorization!");
        }

        @Override
        public java.io.BufferedReader getReader() {
            touched = true;
            throw new AssertionError("Body reader accessed before authorization!");
        }

        @Override
        public Collection<Part> getParts() {
            touched = true;
            throw new AssertionError("Multipart parts accessed before authorization!");
        }

        @Override
        public Part getPart(String name) {
            touched = true;
            throw new AssertionError("Multipart part accessed before authorization!");
        }

        boolean wasTouched() {
            return touched;
        }
    }

    private MockHttpServletRequest multipartPost(String uri, String contextPath, String servletPath) {
        MockHttpServletRequest req = new MockHttpServletRequest("POST", uri);
        req.setContextPath(contextPath);
        if (servletPath != null) {
            req.setServletPath(servletPath);
        }
        req.setContentType("multipart/form-data; boundary=---kc-test");
        req.setContent("synthetic-multipart-body".getBytes());
        return req;
    }

    // =========================================================================
    // Finding 1: Pre-multipart Route Coverage
    // =========================================================================

    @Test
    void malformedAndEncodedVariantsRejectedBeforeMultipartParsing() throws Exception {
        ReportUploadAuthPreFilter filter = preFilter(Clock.fixed(T0, ZoneOffset.UTC));

        List<String[]> variants = List.of(
                new String[]{"/api/appointments/abc/reports", "", null},
                new String[]{"/api/appointments/-1/reports", "", null},
                new String[]{"/api/appointments/0/reports", "", null},
                new String[]{"/api/appointments/99999999999999999999999/reports", "", null},
                new String[]{"/api/appointments/%31%30%30/reports", "", null},
                new String[]{"/api/appointments/100%20/reports", "", null},
                new String[]{"/api/appointments/100%2Ffoo/reports", "", null},
                new String[]{"/api/appointments/100/%72eports", "", null},
                new String[]{"/api/appointments/100/reports%2F", "", null},
                new String[]{"/api/appointments/100;jsessionid=xyz/reports", "", null},
                new String[]{"/api/appointments/100/reports;v=1", "", null},
                new String[]{"//api//appointments//100//reports", "", null},
                new String[]{"/backend/api/appointments/abc/reports", "/backend", null},
                new String[]{"/backend/api/appointments/%31%30%30/reports", "/backend", null},
                new String[]{"/api/appointments/%61bc/reports", "", "/api/appointments/abc/reports"}
        );

        // 1) Anonymous requests -> 401 before DB lookup or body read
        for (String[] v : variants) {
            StrictNoBodyRequest req = new StrictNoBodyRequest(multipartPost(v[0], v[1], v[2]));
            MockHttpServletResponse res = new MockHttpServletResponse();
            MockFilterChain chain = new MockFilterChain();
            filter.doFilter(req, res, chain);

            assertEquals(HttpStatus.UNAUTHORIZED.value(), res.getStatus(), "Expected 401 anon for " + v[0]);
            assertFalse(req.wasTouched(), "Body touched for anon " + v[0]);
            assertNull(chain.getRequest(), "Filter chain invoked for anon " + v[0]);
        }

        // 2) Requests carrying invalid token -> 400 before DB lookup or body read
        for (String[] v : variants) {
            MockHttpServletRequest raw = multipartPost(v[0], v[1], v[2]);
            raw.addHeader("X-Report-Token", "invalid-token-value");
            StrictNoBodyRequest req = new StrictNoBodyRequest(raw);
            MockHttpServletResponse res = new MockHttpServletResponse();
            MockFilterChain chain = new MockFilterChain();
            filter.doFilter(req, res, chain);

            assertEquals(HttpStatus.BAD_REQUEST.value(), res.getStatus(), "Expected 400 for malformed " + v[0]);
            assertFalse(req.wasTouched(), "Body touched for malformed " + v[0]);
            assertNull(chain.getRequest(), "Filter chain invoked for malformed " + v[0]);
        }

        // 3) Authenticated ADMIN on malformed/encoded path -> 400 before DB lookup or body read
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(
                        "admin", null, List.of(new SimpleGrantedAuthority("ROLE_ADMIN"))));
        for (String[] v : variants) {
            StrictNoBodyRequest req = new StrictNoBodyRequest(multipartPost(v[0], v[1], v[2]));
            MockHttpServletResponse res = new MockHttpServletResponse();
            MockFilterChain chain = new MockFilterChain();
            filter.doFilter(req, res, chain);

            assertEquals(HttpStatus.BAD_REQUEST.value(), res.getStatus(), "Expected 400 admin for " + v[0]);
            assertFalse(req.wasTouched(), "Body touched for admin " + v[0]);
            assertNull(chain.getRequest(), "Filter chain invoked for admin " + v[0]);
        }

        verifyNoInteractions(appointmentRepository);
    }

    @Test
    void trailingSlashAndContextPathFollowFullAuthorizationRules() throws Exception {
        Clock clock = Clock.fixed(T0, ZoneOffset.UTC);
        ReportAccessService rptSvc = new ReportAccessService(REPORT_SECRET, "", clock);
        ReportUploadAuthPreFilter filter = preFilter(clock);

        Appointment appt = existingAppt();
        String validPatientToken = rptSvc.generatePatientReportToken(appt);
        when(appointmentRepository.findById(100L)).thenReturn(Optional.of(appt));

        List<String[]> canonicalRoutes = List.of(
                new String[]{"/api/appointments/100/reports", ""},
                new String[]{"/api/appointments/100/reports/", ""},
                new String[]{"/backend/api/appointments/100/reports", "/backend"},
                new String[]{"/backend/api/appointments/100/reports/", "/backend"}
        );

        for (String[] route : canonicalRoutes) {
            // Anonymous -> 401
            StrictNoBodyRequest anonReq = new StrictNoBodyRequest(multipartPost(route[0], route[1], null));
            MockHttpServletResponse anonRes = new MockHttpServletResponse();
            MockFilterChain anonChain = new MockFilterChain();
            filter.doFilter(anonReq, anonRes, anonChain);
            assertEquals(HttpStatus.UNAUTHORIZED.value(), anonRes.getStatus());
            assertFalse(anonReq.wasTouched());
            assertNull(anonChain.getRequest());

            // Invalid token -> 403
            MockHttpServletRequest badRaw = multipartPost(route[0], route[1], null);
            badRaw.addHeader("X-Report-Token", "bad.token");
            StrictNoBodyRequest badReq = new StrictNoBodyRequest(badRaw);
            MockHttpServletResponse badRes = new MockHttpServletResponse();
            MockFilterChain badChain = new MockFilterChain();
            filter.doFilter(badReq, badRes, badChain);
            assertEquals(HttpStatus.FORBIDDEN.value(), badRes.getStatus());
            assertFalse(badReq.wasTouched());
            assertNull(badChain.getRequest());

            // Valid patient token -> pass-through without body read
            MockHttpServletRequest patRaw = multipartPost(route[0], route[1], null);
            patRaw.addHeader("X-Report-Token", validPatientToken);
            StrictNoBodyRequest patReq = new StrictNoBodyRequest(patRaw);
            MockFilterChain patChain = new MockFilterChain();
            filter.doFilter(patReq, new MockHttpServletResponse(), patChain);
            assertNotNull(patChain.getRequest(), "Valid patient rejected on " + route[0]);
            assertFalse(patReq.wasTouched());

            // Assigned doctor ("5") -> pass-through
            SecurityContextHolder.getContext().setAuthentication(
                    new UsernamePasswordAuthenticationToken(
                            "5", null, List.of(new SimpleGrantedAuthority("ROLE_DOCTOR"))));
            StrictNoBodyRequest docReq = new StrictNoBodyRequest(multipartPost(route[0], route[1], null));
            MockFilterChain docChain = new MockFilterChain();
            filter.doFilter(docReq, new MockHttpServletResponse(), docChain);
            assertNotNull(docChain.getRequest(), "Assigned doctor rejected on " + route[0]);
            assertFalse(docReq.wasTouched());

            // Admin -> pass-through
            SecurityContextHolder.getContext().setAuthentication(
                    new UsernamePasswordAuthenticationToken(
                            "admin", null, List.of(new SimpleGrantedAuthority("ROLE_ADMIN"))));
            StrictNoBodyRequest adminReq = new StrictNoBodyRequest(multipartPost(route[0], route[1], null));
            MockFilterChain adminChain = new MockFilterChain();
            filter.doFilter(adminReq, new MockHttpServletResponse(), adminChain);
            assertNotNull(adminChain.getRequest(), "Admin rejected on " + route[0]);
            assertFalse(adminReq.wasTouched());

            SecurityContextHolder.clearContext();
        }
    }

    @Test
    void nonUploadRoutesRemainSkippedByPreFilter() throws Exception {
        ReportUploadAuthPreFilter filter = preFilter(Clock.fixed(T0, ZoneOffset.UTC));

        MockHttpServletRequest[] skipped = {
            new MockHttpServletRequest("GET", "/api/appointments/100/reports"),
            new MockHttpServletRequest("DELETE", "/api/appointments/100/reports/RPT-1"),
            new MockHttpServletRequest("POST", "/api/appointments/100/reports/verification/request"),
            new MockHttpServletRequest("POST", "/api/appointments/100/reports/verification/verify"),
            new MockHttpServletRequest("POST", "/api/appointments")
        };

        for (MockHttpServletRequest req : skipped) {
            MockFilterChain chain = new MockFilterChain();
            filter.doFilter(req, new MockHttpServletResponse(), chain);
            assertNotNull(chain.getRequest(), "Unexpectedly blocked " + req.getMethod() + " " + req.getRequestURI());
        }
        verifyNoInteractions(appointmentRepository);
    }

    // =========================================================================
    // Finding 2: Appointment ID Anti-Enumeration
    // =========================================================================

    @Test
    void preFilterReturnsIndistinguishableResponsesForUnknownVsExistingAppointments() throws Exception {
        Clock pastClock = Clock.fixed(T0.minusSeconds(25L * 3600L), ZoneOffset.UTC);
        Clock nowClock = Clock.fixed(T0, ZoneOffset.UTC);
        ReportAccessService pastRptSvc = new ReportAccessService(REPORT_SECRET, "", pastClock);
        MeetingAccessService meetSvc = new MeetingAccessService(MEET_SECRET);
        ReportUploadAuthPreFilter filter = preFilter(nowClock);

        Appointment existing = existingAppt();
        String expiredToken = pastRptSvc.generatePatientReportToken(existing);
        String meetingToken = meetSvc.generateToken("KC-ENUM100", "PATIENT");
        String malformedToken = "not-a-valid-token";
        String wrongSigToken = "YWJj.ZGVm";

        when(appointmentRepository.findById(100L)).thenReturn(Optional.of(existing));
        when(appointmentRepository.findById(999L)).thenReturn(Optional.empty());

        // Compare missing token (401)
        MockHttpServletResponse missExisting = runFilter(filter, "/api/appointments/100/reports", null);
        MockHttpServletResponse missUnknown = runFilter(filter, "/api/appointments/999/reports", null);
        assertEquals(HttpStatus.UNAUTHORIZED.value(), missExisting.getStatus());
        assertEquals(missExisting.getStatus(), missUnknown.getStatus());
        assertEquals(missExisting.getContentType(), missUnknown.getContentType());
        assertEquals(missExisting.getContentAsString(), missUnknown.getContentAsString());

        // Compare invalid, expired, malformed, and meeting tokens (all identical 403)
        List<String> badTokens = List.of(wrongSigToken, expiredToken, malformedToken, meetingToken);
        String baselineBody = null;
        for (String tok : badTokens) {
            MockHttpServletResponse exRes = runFilter(filter, "/api/appointments/100/reports", tok);
            MockHttpServletResponse unRes = runFilter(filter, "/api/appointments/999/reports", tok);

            assertEquals(HttpStatus.FORBIDDEN.value(), exRes.getStatus());
            assertEquals(exRes.getStatus(), unRes.getStatus());
            assertEquals(exRes.getContentType(), unRes.getContentType());
            assertEquals(exRes.getContentAsString(), unRes.getContentAsString());
            if (baselineBody == null) {
                baselineBody = exRes.getContentAsString();
            } else {
                assertEquals(baselineBody, exRes.getContentAsString());
            }
            assertNoLeak(exRes.getContentAsString(), tok);
        }

        // Unassigned doctor cannot distinguish existing 100 from unknown 999
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(
                        "99", null, List.of(new SimpleGrantedAuthority("ROLE_DOCTOR"))));
        MockHttpServletResponse docExisting = runFilter(filter, "/api/appointments/100/reports", null);
        MockHttpServletResponse docUnknown = runFilter(filter, "/api/appointments/999/reports", null);
        assertEquals(HttpStatus.FORBIDDEN.value(), docExisting.getStatus());
        assertEquals(docExisting.getStatus(), docUnknown.getStatus());
        assertEquals(docExisting.getContentAsString(), docUnknown.getContentAsString());

        // Authenticated ADMIN still gets 404 on unknown appointment 999
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(
                        "admin", null, List.of(new SimpleGrantedAuthority("ROLE_ADMIN"))));
        MockHttpServletResponse adminUnknown = runFilter(filter, "/api/appointments/999/reports", null);
        assertEquals(HttpStatus.NOT_FOUND.value(), adminUnknown.getStatus());
    }

    @Test
    void reportControllerAndServicePreventAppointmentEnumerationAcrossGetAndDelete() {
        Clock pastClock = Clock.fixed(T0.minusSeconds(25L * 3600L), ZoneOffset.UTC);
        Clock nowClock = Clock.fixed(T0, ZoneOffset.UTC);
        ReportAccessService pastRptSvc = new ReportAccessService(REPORT_SECRET, "", pastClock);
        ReportAccessService nowRptSvc = new ReportAccessService(REPORT_SECRET, "", nowClock);
        MedicalReportController ctrl = reportController(nowClock);

        Appointment existing = existingAppt();
        String expiredToken = pastRptSvc.generatePatientReportToken(existing);
        String validToken = nowRptSvc.generatePatientReportToken(existing);

        when(appointmentRepository.findById(100L)).thenReturn(Optional.of(existing));
        when(appointmentRepository.findById(999L)).thenReturn(Optional.empty());
        when(reportRepository.findByAppointmentIdAndStatusOrderByCreatedAtAsc(100L, "ACTIVE"))
                .thenReturn(List.of());

        // GET /reports missing token -> identical 401
        ResponseEntity<?> miss100 = ctrl.listReports(100L, null);
        ResponseEntity<?> miss999 = ctrl.listReports(999L, null);
        assertEquals(HttpStatus.UNAUTHORIZED, miss100.getStatusCode());
        assertEquals(miss100.getStatusCode(), miss999.getStatusCode());
        assertEquals(miss100.getBody(), miss999.getBody());

        // GET /reports invalid / expired / malformed token -> identical 403
        for (String tok : List.of("bad.sig", expiredToken, "malformed")) {
            ResponseEntity<?> r100 = ctrl.listReports(100L, tok);
            ResponseEntity<?> r999 = ctrl.listReports(999L, tok);
            assertEquals(HttpStatus.FORBIDDEN, r100.getStatusCode());
            assertEquals(r100.getStatusCode(), r999.getStatusCode());
            assertEquals(r100.getBody(), r999.getBody());
            assertNoLeak(String.valueOf(r100.getBody()), tok);
        }

        // GET /reports/{reportId}/access unknown vs existing -> identical 403
        ResponseEntity<?> acc100 = ctrl.refreshReportSignedUrl(100L, "RPT-ABCDEF0123456789", "bad.sig");
        ResponseEntity<?> acc999 = ctrl.refreshReportSignedUrl(999L, "RPT-ABCDEF0123456789", "bad.sig");
        assertEquals(HttpStatus.FORBIDDEN, acc100.getStatusCode());
        assertEquals(acc100.getStatusCode(), acc999.getStatusCode());
        assertEquals(acc100.getBody(), acc999.getBody());

        // DELETE /reports/{reportId} unknown vs existing -> identical 403
        ResponseEntity<?> del100 = ctrl.deleteReport(100L, "RPT-ABCDEF0123456789", "bad.sig");
        ResponseEntity<?> del999 = ctrl.deleteReport(999L, "RPT-ABCDEF0123456789", "bad.sig");
        assertEquals(HttpStatus.FORBIDDEN, del100.getStatusCode());
        assertEquals(del100.getStatusCode(), del999.getStatusCode());
        assertEquals(del100.getBody(), del999.getBody());

        // Valid patient token still lists reports cleanly (200)
        assertEquals(HttpStatus.OK, ctrl.listReports(100L, validToken).getStatusCode());

        // Authenticated ADMIN still gets 404 on unknown appointment 999
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(
                        "admin", null, List.of(new SimpleGrantedAuthority("ROLE_ADMIN"))));
        assertEquals(HttpStatus.NOT_FOUND, ctrl.listReports(999L, null).getStatusCode());
        assertEquals(HttpStatus.OK, ctrl.listReports(100L, null).getStatusCode());
    }

    private MockHttpServletResponse runFilter(
            ReportUploadAuthPreFilter filter,
            String uri,
            String reportToken) throws Exception {
        MockHttpServletRequest raw = multipartPost(uri, "", null);
        if (reportToken != null) {
            raw.addHeader("X-Report-Token", reportToken);
        }
        StrictNoBodyRequest req = new StrictNoBodyRequest(raw);
        MockHttpServletResponse res = new MockHttpServletResponse();
        MockFilterChain chain = new MockFilterChain();
        filter.doFilter(req, res, chain);
        assertFalse(req.wasTouched(), "Body must never be touched on rejected request " + uri);
        assertNull(chain.getRequest(), "Filter chain must not proceed on rejected request " + uri);
        return res;
    }

    private void assertNoLeak(String body, String token) {
        assertTrue(body != null && !body.isBlank());
        assertFalse(body.contains("Jane"));
        assertFalse(body.contains("jane@example.test"));
        assertFalse(body.contains("9876500000"));
        assertFalse(body.contains("KC-ENUM100"));
        assertFalse(body.contains(token));
    }
}
