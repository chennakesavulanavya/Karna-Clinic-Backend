package com.karnaclinic.security;

import java.io.IOException;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.filter.OncePerRequestFilter;

import com.karnaclinic.entity.Appointment;
import com.karnaclinic.repository.AppointmentRepository;
import com.karnaclinic.service.MeetingAccessService;
import com.karnaclinic.service.ReportAccessService;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

/**
 * Lightweight pre-multipart authorization filter strictly covering every request path
 * that can reach {@code POST /api/appointments/{id}/reports} (P272R-MED-01, Phase 2.7.3.1).
 *
 * <p><b>Route coverage (aligned with {@code SecurityConfig}'s {@code /api/appointments/*\/reports}):</b></p>
 * <ul>
 *   <li>Inspects both the raw context-relative {@code requestURI} and {@code servletPath + pathInfo}
 *       so numeric IDs, non-numeric IDs, trailing slashes, repeated slashes, matrix parameters
 *       ({@code ;...}), and percent-encoded variants (e.g., {@code %31%30%30}, {@code %72eports},
 *       {@code reports%2F}) are all intercepted <b>before</b> {@code StandardServletMultipartResolver}
 *       parses or buffers request bodies.</li>
 *   <li>Registered strictly inside Spring Security's filter chain <b>after</b>
 *       {@link BearerTokenAuthFilter} (NOT annotated with {@code @Component}) so it executes
 *       exactly once.</li>
 * </ul>
 *
 * <p><b>Anti-enumeration guarantees (Finding 2):</b></p>
 * <ul>
 *   <li>Anonymous callers (missing both Bearer principal and {@code X-Report-Token}) receive
 *       the identical {@code 401} response for existing, unknown, and malformed IDs without
 *       querying the database or reading the body.</li>
 *   <li>Invalid, expired, malformed, or wrong-owner {@code X-Report-Token} callers and
 *       non-admin authenticated callers (including {@code ROLE_DOCTOR}) receive the identical
 *       {@code 403} response for both existing and unknown numeric appointment IDs.</li>
 *   <li>Only {@code ROLE_ADMIN} receives {@code 404} for a missing appointment.</li>
 * </ul>
 *
 * <p>Service-level authorization inside {@code MedicalReportService} remains intact as
 * defense in depth.</p>
 */
public class ReportUploadAuthPreFilter extends OncePerRequestFilter {

    /** Canonical path: strictly positive digits segment and optional trailing slash. */
    private static final Pattern CANONICAL_UPLOAD_PATH =
            Pattern.compile("^/api/appointments/([0-9]+)/reports/?$");
    /** Broad single-segment matcher catching non-numeric, encoded, trailing-slash, and matrix variants. */
    private static final Pattern BROAD_UPLOAD_PATH =
            Pattern.compile("^/api/appointments/([^/]+)/reports/?$");
    private static final String REPORT_TOKEN_HEADER = "X-Report-Token";
    private static final String UNAUTHENTICATED_MSG =
            "Authentication required to access medical reports.";
    private static final String FORBIDDEN_MSG =
            "Not authorized to access reports for this appointment.";

    private final AppointmentRepository appointmentRepository;
    private final MeetingAccessService meetingAccessService;
    private final ReportAccessService reportAccessService;

    private record RouteMatch(boolean canonical, String rawIdSegment) {}

    public ReportUploadAuthPreFilter(
            AppointmentRepository appointmentRepository,
            MeetingAccessService meetingAccessService,
            ReportAccessService reportAccessService) {
        this.appointmentRepository = appointmentRepository;
        this.meetingAccessService = meetingAccessService;
        this.reportAccessService = reportAccessService;
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        if (!"POST".equalsIgnoreCase(request.getMethod())) {
            return true;
        }
        return matchUploadRoute(request) == null;
    }

    @Override
    protected void doFilterInternal(
            HttpServletRequest request,
            HttpServletResponse response,
            FilterChain filterChain) throws ServletException, IOException {

        RouteMatch match = matchUploadRoute(request);
        if (match == null) {
            filterChain.doFilter(request, response);
            return;
        }

        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        boolean hasAuthenticatedPrincipal = auth != null
                && auth.isAuthenticated()
                && !"anonymousUser".equals(auth.getPrincipal());
        String reportToken = request.getHeader(REPORT_TOKEN_HEADER);
        boolean hasReportToken = reportToken != null && !reportToken.isBlank();

        // Check 1: Fail fast BEFORE ID inspection, DB lookup, or multipart body read if anonymous.
        // Identical 401 across existing, unknown, and malformed IDs prevents enumeration.
        if (!hasAuthenticatedPrincipal && !hasReportToken) {
            writePlainError(response, HttpStatus.UNAUTHORIZED, UNAUTHENTICATED_MSG);
            return;
        }

        // Check 2: Reject non-canonical / encoded / matrix-param / malformed upload paths BEFORE
        // multipart parsing or DB lookup (zero existence oracle).
        if (!match.canonical()) {
            writePlainError(response, HttpStatus.BAD_REQUEST, "Invalid appointment ID.");
            return;
        }

        long appointmentId;
        try {
            appointmentId = Long.parseLong(match.rawIdSegment());
            if (appointmentId <= 0) {
                writePlainError(response, HttpStatus.BAD_REQUEST, "Invalid appointment ID.");
                return;
            }
        } catch (NumberFormatException ex) {
            writePlainError(response, HttpStatus.BAD_REQUEST, "Invalid appointment ID.");
            return;
        }

        // Check 3: Anti-enumeration lookup and authorization check (zero body read).
        Optional<Appointment> appointmentOpt = appointmentRepository.findById(appointmentId);
        if (appointmentOpt.isEmpty()) {
            if (meetingAccessService.isAuthenticatedAdmin()) {
                writePlainError(response, HttpStatus.NOT_FOUND, "Appointment not found.");
                return;
            }
            // Identical 403 as existing appointment with invalid/expired/malformed/wrong-owner token.
            writePlainError(response, HttpStatus.FORBIDDEN, FORBIDDEN_MSG);
            return;
        }
        Appointment appointment = appointmentOpt.get();

        // Preserve exact Admin, assigned Doctor, and Patient X-Report-Token rules.
        if (meetingAccessService.isAuthenticatedAdmin()
                || meetingAccessService.isAuthenticatedOwnerOrAdmin(appointment)
                || (hasReportToken && reportAccessService.verifyPatientReportToken(reportToken, appointment))) {
            filterChain.doFilter(request, response);
            return;
        }

        writePlainError(response, HttpStatus.FORBIDDEN, FORBIDDEN_MSG);
    }

    /**
     * Checks both context-relative {@code requestURI} and {@code servletPath + pathInfo}.
     * Returns {@code null} when the request does not target the report-upload route, a
     * canonical {@link RouteMatch} for clean {@code /api/appointments/{digits}/reports/?},
     * or a non-canonical {@link RouteMatch} for malformed, encoded, duplicate-slash, or
     * matrix-parameter variants so they are rejected prior to multipart parsing.
     */
    private RouteMatch matchUploadRoute(HttpServletRequest request) {
        String rawPath = extractRelativeUri(request);
        String servletPath = buildServletPath(request);

        Matcher canonicalMatcher = CANONICAL_UPLOAD_PATH.matcher(rawPath);
        if (canonicalMatcher.matches()) {
            // Confirm servletPath (if populated by container/mock) does not disagree with rawPath.
            if (servletPath.isEmpty() || CANONICAL_UPLOAD_PATH.matcher(servletPath).matches()) {
                return new RouteMatch(true, canonicalMatcher.group(1));
            }
        }

        // Check broad raw path (catches non-numeric IDs like abc, %31%30%30, 100%2Ffoo, -1).
        Matcher rawBroad = BROAD_UPLOAD_PATH.matcher(rawPath);
        if (rawBroad.matches()) {
            return new RouteMatch(false, rawBroad.group(1));
        }

        // Normalize duplicate slashes and strip matrix parameters per segment (catches //, ;jsessionid=).
        String normalizedRaw = normalizeSlashesAndMatrixParams(rawPath);
        Matcher normalizedBroad = BROAD_UPLOAD_PATH.matcher(normalizedRaw);
        if (normalizedBroad.matches()) {
            return new RouteMatch(false, normalizedBroad.group(1));
        }

        // Safely percent-decode (preserving literal '+') to catch %72eports, reports%2F, etc.
        String decoded = safePercentDecode(normalizedRaw);
        if (decoded != null) {
            String normalizedDecoded = normalizeSlashesAndMatrixParams(decoded);
            Matcher decodedBroad = BROAD_UPLOAD_PATH.matcher(normalizedDecoded);
            if (decodedBroad.matches()) {
                return new RouteMatch(false, decodedBroad.group(1));
            }
        }

        // Also check servletPath + pathInfo directly in case the container decoded or rewrote it.
        if (!servletPath.isEmpty()) {
            String normalizedServlet = normalizeSlashesAndMatrixParams(servletPath);
            Matcher servletBroad = BROAD_UPLOAD_PATH.matcher(normalizedServlet);
            if (servletBroad.matches()) {
                return new RouteMatch(false, servletBroad.group(1));
            }
        }

        return null;
    }

    private String extractRelativeUri(HttpServletRequest request) {
        String uri = request.getRequestURI();
        if (uri == null) {
            return "";
        }
        String contextPath = request.getContextPath();
        if (contextPath != null && !contextPath.isEmpty() && uri.startsWith(contextPath)) {
            return uri.substring(contextPath.length());
        }
        return uri;
    }

    private String buildServletPath(HttpServletRequest request) {
        String servletPath = request.getServletPath() != null ? request.getServletPath() : "";
        String pathInfo = request.getPathInfo() != null ? request.getPathInfo() : "";
        return servletPath + pathInfo;
    }

    private String normalizeSlashesAndMatrixParams(String path) {
        if (path == null || path.isEmpty()) {
            return "";
        }
        // Collapse repeated slashes strictly for variant detection.
        String collapsed = path.replaceAll("/+", "/");
        String[] segments = collapsed.split("/", -1);
        StringBuilder out = new StringBuilder(collapsed.length());
        for (int i = 0; i < segments.length; i++) {
            if (i > 0) {
                out.append('/');
            }
            String seg = segments[i];
            int semi = seg.indexOf(';');
            out.append(semi >= 0 ? seg.substring(0, semi) : seg);
        }
        return out.toString();
    }

    private String safePercentDecode(String path) {
        try {
            // Preserve literal '+' characters (URLDecoder otherwise turns '+' into space).
            return URLDecoder.decode(path.replace("+", "%2B"), StandardCharsets.UTF_8);
        } catch (IllegalArgumentException ex) {
            return null;
        }
    }

    private void writePlainError(HttpServletResponse response, HttpStatus status, String message) throws IOException {
        response.setStatus(status.value());
        response.setContentType(MediaType.TEXT_PLAIN_VALUE);
        response.getWriter().write(message);
        response.getWriter().flush();
    }
}
