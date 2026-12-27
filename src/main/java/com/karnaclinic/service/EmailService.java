package com.karnaclinic.service;

import java.util.Base64;
import java.util.HashMap;
import java.util.Map;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.stereotype.Service;
import org.springframework.web.client.RestTemplate;

import com.karnaclinic.entity.Appointment;
import com.karnaclinic.entity.Prescription;

/**
 * Outbound transactional email service powered by the Brevo HTTP REST API
 * ({@code https://api.brevo.com/v3/smtp/email}).
 *
 * <p>Architectural role: Dispatches patient and admin notifications for appointment
 * confirmations, upcoming-consultation reminders, and ready prescriptions. Uses Brevo's
 * HTTPS API rather than {@code spring-boot-starter-mail} SMTP (even though SMTP properties
 * exist in {@code application.properties}).</p>
 *
 * <p><b>Verified implementation notes and caveats:</b></p>
 * <ul>
 *   <li>Instantiates {@code new RestTemplate()} per request instead of injecting the shared
 *       {@code RestTemplate} bean registered in {@code WebConfig}.</li>
 *   <li>Hardcodes the sender email address inside both {@link #sendEmail} and
 *       {@link #sendEmailWithAttachment} instead of reading from configuration.</li>
 *   <li>Interpolates user-supplied values directly into HTML templates via
 *       {@code String.formatted(...)} without HTML escaping (HTML injection risk).</li>
 *   <li>{@link #sendPrescriptionEmailWithPdf} (Base64 PDF attachment helper) is currently
 *       unused; {@code PrescriptionService} calls {@link #sendPrescriptionEmail} (link only).</li>
 *   <li>{@link #sendAdminAppointmentReminder} states {@code "approximately 30 minutes"}
 *       although {@code AppointmentReminderService} triggers at 15–20 minutes.</li>
 *   <li>Swallows delivery errors so transient email outages never break booking or
 *       prescription persistence.</li>
 * </ul>
 */
@Service
public class EmailService {

    @Value("${BREVO_API_KEY}")
    private String brevoApiKey;

    @Value("${ADMIN_EMAIL}")
    private String adminEmail;

    /*
     * Example:
     * FRONTEND_URL=https://karnaclinic.com
     *
     * Prescription link:
     * https://karnaclinic.com/prescription/view/87
     */
    // Single canonical property path bound via application.properties (BREVO_SENDER_EMAIL).
    @Value("${brevo.sender.email:sravsvr2023@gmail.com}")
    private String senderEmail = "sravsvr2023@gmail.com";

    @Value("${FRONTEND_URL}")
    private String frontendUrl;

    private final MeetingAccessService meetingAccessService;

    public EmailService(MeetingAccessService meetingAccessService) {
        this.meetingAccessService = meetingAccessService;
    }

    /**
     * Builds the consultation-link HTML block safely. Emits a Join button ONLY when
     * the appointment has a verified {@code READY} Google Meet URL — never renders
     * {@code href="null"} or misleads patients when Meet creation is pending/failed.
     */
    private String buildMeetingSectionHtml(Appointment appointment, boolean isAdmin) {
        if (meetingAccessService.hasJoinableMeeting(appointment)) {
            String link = appointment.getMeetingLink().trim();
            if (isAdmin) {
                return """
                        <p><b>Google Meet Link:</b></p>
                        <a href="%s">%s</a>
                        """.formatted(link, link);
            }
            return """
                    <h3 style="color:#2563eb;">Online Consultation (Google Meet)</h3>
                    <p>Join your consultation using the button below.</p>
                    <a href="%s"
                       style="display:inline-block;padding:14px 24px;background:#2563eb;color:white;text-decoration:none;border-radius:8px;font-weight:bold;">
                        Join Google Meet
                    </a>
                    <br><br>
                    <p><b>Meeting Link:</b></p>
                    <p><a href="%s">%s</a></p>
                    """.formatted(link, link, link);
        }

        if (isAdmin) {
            String status = appointment.getMeetingStatus() != null ? appointment.getMeetingStatus() : "PENDING";
            return """
                    <p><b>Google Meet Status:</b> %s (link not ready yet — check the Admin Portal)</p>
                    """.formatted(status);
        }
        return """
                <h3 style="color:#2563eb;">Online Consultation (Google Meet)</h3>
                <p>Your Google Meet consultation link is being prepared and will be sent separately as soon as it is ready.</p>
                """;
    }


    /*
     * ============================================================
     * COMMON EMAIL METHOD
     * ============================================================
     */

    /**
     * Posts an HTML email payload to Brevo's REST API ({@code /v3/smtp/email}).
     * Skips silently when {@code toEmail} is blank because patient email is optional.
     * Creates a new {@link RestTemplate} instance per call and uses a hardcoded sender address.
     */
    private void sendEmail(
            String toEmail,
            String toName,
            String subject,
            String htmlContent) {
        sendEmailChecked(toEmail, toName, subject, htmlContent);
    }

    /**
     * Posts an HTML email to Brevo and reports actual delivery success so callers can
     * track email delivery independently without silent swallowed failures (GM-CR-04).
     *
     * @return {@code true} if skipped (blank optional address) or accepted by Brevo (2xx);
     *         {@code false} on HTTP/network failure
     */
    private boolean sendEmailChecked(
            String toEmail,
            String toName,
            String subject,
            String htmlContent) {

        if (toEmail == null || toEmail.trim().isEmpty()) {
            System.out.println("Patient email not provided. Email notification skipped.");
            return true;
        }

        try {
            RestTemplate restTemplate = createRestTemplate();

            HttpHeaders headers = new HttpHeaders();
            headers.setContentType(MediaType.APPLICATION_JSON);
            headers.set("api-key", brevoApiKey);

            Map<String, Object> body = new HashMap<>();
            body.put("sender", Map.of("name", "Karna Clinic", "email", senderEmail));
            body.put("to", new Object[]{
                    Map.of("email", toEmail, "name", toName != null ? toName : "Patient")
            });
            body.put("subject", subject);
            body.put("htmlContent", htmlContent);

            var response = restTemplate.postForEntity(
                    "https://api.brevo.com/v3/smtp/email",
                    new HttpEntity<>(body, headers),
                    String.class);

            return response != null && response.getStatusCode().is2xxSuccessful();
        } catch (Exception e) {
            System.err.println("Email sending failed (Brevo error): " + e.getClass().getSimpleName());
            return false;
        }
    }

    static final int BREVO_CONNECT_TIMEOUT_MS = 10_000;
    static final int BREVO_READ_TIMEOUT_MS = 15_000;

    /**
     * Package-private factory with bounded connect/read timeouts so Brevo outages or
     * slow responses never pin Tomcat worker threads indefinitely (P272R-MED-03).
     * Also lets unit tests mock HTTP errors or timeouts without hitting Brevo.
     */
    RestTemplate createRestTemplate() {
        SimpleClientHttpRequestFactory factory = new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(BREVO_CONNECT_TIMEOUT_MS);
        factory.setReadTimeout(BREVO_READ_TIMEOUT_MS);
        return new RestTemplate(factory);
    }


    /**
     * Sends a single-use, 10-minute email OTP used to independently verify patient
     * identity before issuing an {@code X-Report-Token} (Phase 2.7.2).
     * Never logs the OTP value, raw email address, or message body.
     */
    public boolean sendPatientReportOtpEmail(
            String toEmail,
            String toName,
            String appointmentRef,
            String otpCode) {
        if (toEmail == null || toEmail.isBlank() || otpCode == null || otpCode.isBlank()) {
            return false;
        }
        String safeName = escapeHtml(toName != null && !toName.isBlank() ? toName.trim() : "Patient");
        String safeRef = escapeHtml(appointmentRef != null ? appointmentRef.trim() : "");
        String safeOtp = escapeHtml(otpCode.trim());
        String subject = "Karna Clinic — Verification Code for Medical Reports";
        String html = """
                <div style="font-family:Arial,sans-serif;max-width:520px;margin:0 auto;padding:24px;border:1px solid #e2e8f0;border-radius:12px;">
                  <h2 style="color:#0f766e;margin-top:0;">Verify Your Identity</h2>
                  <p>Hello %s,</p>
                  <p>Use the verification code below to securely upload or view medical reports for appointment <b>%s</b>:</p>
                  <div style="margin:24px 0;padding:16px;text-align:center;background:#f1f5f9;border-radius:8px;font-size:28px;font-weight:bold;letter-spacing:6px;color:#0f172a;">
                    %s
                  </div>
                  <p style="font-size:13px;color:#475569;">This code expires in <b>10 minutes</b> and can only be used once. If you did not request this code, you can safely ignore this email.</p>
                  <p style="font-size:12px;color:#64748b;margin-bottom:0;">Never share this code with anyone. Karna Clinic will never ask for it by phone.</p>
                </div>
                """.formatted(safeName, safeRef, safeOtp);
        return sendEmailChecked(toEmail.trim(), toName, subject, html);
    }

    private String escapeHtml(String value) {
        if (value == null) {
            return "";
        }
        return value
                .replace("&", "&amp;")
                .replace("<", "&lt;")
                .replace(">", "&gt;")
                .replace("\"", "&quot;")
                .replace("'", "&#39;");
    }

    /*
     * ============================================================
     * APPOINTMENT CONFIRMATION EMAIL
     * ============================================================
     */

    public void sendAppointmentConfirmation(
            Appointment appointment) {

        /*
         * If patient didn't provide email,
         * don't attempt to send confirmation email.
         */
        if (appointment.getEmail() == null
                || appointment.getEmail().trim().isEmpty()) {

            System.out.println(
                    "No patient email provided. " +
                    "Appointment confirmation email skipped."
            );

            return;
        }

        String html = """

                <div style="
                    font-family:Arial,sans-serif;
                    max-width:700px;
                    margin:auto;
                    padding:25px;
                    border:1px solid #e5e7eb;
                    border-radius:12px;
                ">

                    <h2 style="color:#16a34a;">
                        ✅ Appointment Confirmed
                    </h2>

                    <p>
                        Hello <b>%s</b>,
                    </p>

                    <p>
                        Thank you for booking your consultation
                        with <b>Karna Clinic</b>.
                    </p>

                    <hr>

                    <h3>Appointment Details</h3>

                    <table style="
                        width:100%%;
                        border-collapse:collapse;
                    ">

                        <tr>
                            <td><b>Appointment ID</b></td>
                            <td>%s</td>
                        </tr>

                        <tr>
                            <td><b>Doctor</b></td>
                            <td>%s</td>
                        </tr>

                        <tr>
                            <td><b>Specialization</b></td>
                            <td>%s</td>
                        </tr>

                        <tr>
                            <td><b>Date</b></td>
                            <td>%s</td>
                        </tr>

                        <tr>
                            <td><b>Time</b></td>
                            <td>%s</td>
                        </tr>

                    </table>

                    <br>

                    %s

                    <hr>

                    <h3>Important Instructions</h3>

                    <ul>

                        <li>
                            Join the meeting 5 minutes before
                            your scheduled appointment.
                        </li>

                        <li>
                            Keep your Appointment ID handy.
                        </li>

                        <li>
                            Ensure your microphone and camera
                            are working.
                        </li>

                        <li>
                            If you are unable to join,
                            contact Karna Clinic.
                        </li>

                    </ul>

                    <br>

                    <p>
                        Thank you,<br>
                        <b>Karna Clinic</b>
                    </p>

                </div>

                """.formatted(

                appointment.getFullName(),

                appointment.getAppointmentId(),

                appointment.getDoctorName(),

                appointment.getSpecialization(),

                appointment.getAppointmentDate(),

                appointment.getSlot(),

                buildMeetingSectionHtml(appointment, false)
        );


        sendEmail(
                appointment.getEmail(),
                appointment.getFullName(),
                "Appointment Confirmed - Karna Clinic",
                html
        );
    }


    /*
     * ============================================================
     * ADMIN NEW APPOINTMENT EMAIL
     * ============================================================
     */

    public void sendAdminNotification(
            Appointment appointment) {

        String patientEmail =
                appointment.getEmail();

        /*
         * Show readable value when patient
         * didn't provide email.
         */
        if (patientEmail == null
                || patientEmail.trim().isEmpty()) {

            patientEmail = "Not provided";
        }

        String html = """

                <div style="
                    font-family:Arial,sans-serif;
                    max-width:700px;
                    margin:auto;
                    padding:25px;
                    border:1px solid #e5e7eb;
                    border-radius:12px;
                ">

                    <h2 style="color:#16a34a;">
                        📅 New Appointment Booked
                    </h2>

                    <hr>

                    <p>
                        <b>Patient:</b> %s
                    </p>

                    <p>
                        <b>Doctor:</b> %s
                    </p>

                    <p>
                        <b>Specialization:</b> %s
                    </p>

                    <p>
                        <b>Date:</b> %s
                    </p>

                    <p>
                        <b>Time:</b> %s
                    </p>

                    <p>
                        <b>Phone:</b> %s
                    </p>

                    <p>
                        <b>Email:</b> %s
                    </p>

                    <p>
                        <b>Appointment ID:</b> %s
                    </p>

                    %s

                    <br><br>

                    <p>
                        Please be available 5 minutes before
                        the scheduled consultation.
                    </p>

                    <hr>

                    <p>
                        <b>Karna Clinic Admin</b>
                    </p>

                </div>

                """.formatted(

                appointment.getFullName(),

                appointment.getDoctorName(),

                appointment.getSpecialization(),

                appointment.getAppointmentDate(),

                appointment.getSlot(),

                appointment.getPhone(),

                patientEmail,

                appointment.getAppointmentId(),

                buildMeetingSectionHtml(appointment, true)
        );


        /*
         * Admin email is required.
         */
        sendEmail(
                adminEmail,
                "Karna Clinic Admin",
                "New Appointment Booked",
                html
        );
    }


    /*
     * ============================================================
     * PRESCRIPTION EMAIL
     * ============================================================
     */

    public void sendPrescriptionEmail(Prescription prescription) {
        sendPrescriptionEmail(prescription, null);
    }

    /**
     * Sends a prescription-ready email including a scoped expiring {@code RX} capability
     * token so patients open their prescription safely without predictable ID enumeration.
     */
    public void sendPrescriptionEmail(
            Prescription prescription,
            String accessToken) {

        /*
         * Patient email is optional.
         */
        if (prescription.getPatientEmail() == null
                || prescription.getPatientEmail().trim().isEmpty()) {

            System.out.println(
                    "No patient email provided. " +
                    "Prescription email skipped."
            );

            return;
        }

        String tokenQuery = (accessToken != null && !accessToken.isBlank())
                ? "?token=" + java.net.URLEncoder.encode(accessToken, java.nio.charset.StandardCharsets.UTF_8)
                : "";
        String prescriptionLink =
                frontendUrl
                + "/prescription/view/"
                + prescription.getAppointmentId()
                + tokenQuery;


        String html = """

                <div style="
                    font-family:Arial,sans-serif;
                    max-width:700px;
                    margin:auto;
                    padding:25px;
                    border:1px solid #e5e7eb;
                    border-radius:12px;
                ">

                    <h2 style="color:#16a34a;">
                        📄 Your Prescription is Ready
                    </h2>

                    <p>
                        Hello <b>%s</b>,
                    </p>

                    <p>
                        Your doctor has completed your consultation
                        and your prescription is now available.
                    </p>

                    <p>
                        <b>Appointment ID:</b> %s
                    </p>

                    <br>

                    <a href="%s"
                       style="
                            display:inline-block;
                            padding:12px 20px;
                            background:#2563eb;
                            color:white;
                            border-radius:8px;
                            text-decoration:none;
                            font-weight:bold;
                       ">

                        View Prescription

                    </a>

                    <br><br>

                    <p>
                        Or copy and open this link:
                    </p>

                    <p>
                        <a href="%s">%s</a>
                    </p>

                    <br>

                    <p>
                        Please keep this prescription
                        for your medical records.
                    </p>

                    <hr>

                    <p>
                        Thank you,<br>
                        <b>Karna Clinic</b>
                    </p>

                </div>

                """.formatted(

                prescription.getPatientName(),

                prescription.getAppointmentId(),

                prescriptionLink,

                prescriptionLink,

                prescriptionLink
        );


        sendEmail(
                prescription.getPatientEmail(),
                prescription.getPatientName(),
                "Your Karna Clinic Prescription",
                html
        );
    }


    /*
     * ============================================================
     * PRESCRIPTION EMAIL WITH PDF
     * ============================================================
     */

    /**
     * Sends a prescription email containing a Base64-encoded PDF attachment.
     * Note: currently unused; {@code PrescriptionService} calls {@link #sendPrescriptionEmail}.
     */
    public void sendPrescriptionEmailWithPdf(
            String email,
            String patientName,
            String appointmentId,
            byte[] pdf) {

        /*
         * Patient email is optional.
         */
        if (email == null || email.trim().isEmpty()) {

            System.out.println(
                    "No patient email provided. " +
                    "Prescription PDF email skipped."
            );

            return;
        }

        String prescriptionLink =
                frontendUrl
                + "/prescription/view/"
                + appointmentId;


        String encoded =
                Base64.getEncoder()
                        .encodeToString(pdf);


        Object attachment = Map.of(

                "name",
                "Karna-Clinic-Prescription.pdf",

                "content",
                encoded

        );


        String html = """

                <div style="
                    font-family:Arial,sans-serif;
                    max-width:700px;
                    margin:auto;
                    padding:25px;
                    border:1px solid #e5e7eb;
                    border-radius:12px;
                ">

                    <h2 style="color:#16a34a;">
                        📄 Your Prescription is Ready
                    </h2>

                    <p>
                        Hello <b>%s</b>,
                    </p>

                    <p>
                        Your prescription from
                        <b>Karna Clinic</b> is ready.
                    </p>

                    <p>
                        <b>Appointment ID:</b> %s
                    </p>

                    <br>

                    <a href="%s"
                       style="
                            display:inline-block;
                            padding:12px 20px;
                            background:#2563eb;
                            color:white;
                            border-radius:8px;
                            text-decoration:none;
                            font-weight:bold;
                       ">

                        View Prescription

                    </a>

                    <br><br>

                    <p>
                        Your prescription PDF is also
                        attached to this email.
                    </p>

                    <p>
                        Please keep it for your records.
                    </p>

                    <hr>

                    <p>
                        Thank you,<br>
                        <b>Karna Clinic</b>
                    </p>

                </div>

                """.formatted(

                patientName,

                appointmentId,

                prescriptionLink
        );


        sendEmailWithAttachment(

                email,

                patientName,

                "Your Karna Clinic Prescription",

                html,

                attachment
        );
    }


    /*
     * ============================================================
     * SEND EMAIL WITH ATTACHMENT
     * ============================================================
     */

    private void sendEmailWithAttachment(
            String email,
            String name,
            String subject,
            String html,
            Object attachment) {

        /*
         * Optional email handling.
         */
        if (email == null || email.trim().isEmpty()) {

            System.out.println(
                    "Email not provided. " +
                    "Email with attachment skipped."
            );

            return;
        }

        try {

            RestTemplate restTemplate =
                    createRestTemplate();


            HttpHeaders headers =
                    new HttpHeaders();

            headers.setContentType(
                    MediaType.APPLICATION_JSON
            );

            headers.set(
                    "api-key",
                    brevoApiKey
            );


            Map<String, Object> body =
                    new HashMap<>();


            body.put(
                    "sender",
                    Map.of(
                            "name",
                            "Karna Clinic",
                            "email",
                            senderEmail
                    )
            );


            body.put(
                    "to",
                    new Object[]{
                            Map.of(
                                    "email",
                                    email,
                                    "name",
                                    name != null
                                            ? name
                                            : "Patient"
                            )
                    }
            );


            body.put(
                    "subject",
                    subject
            );


            body.put(
                    "htmlContent",
                    html
            );


            body.put(
                    "attachment",
                    new Object[]{
                            attachment
                    }
            );


            restTemplate.postForEntity(

                    "https://api.brevo.com/v3/smtp/email",

                    new HttpEntity<>(
                            body,
                            headers
                    ),

                    String.class
            );


            System.out.println(
                    "Prescription PDF email sent successfully to: "
                    + email
            );


        } catch (Exception e) {

            System.err.println(
                    "Prescription PDF email failed for: "
                    + email
            );

            e.printStackTrace();
        }
    }


    /*
     * ============================================================
     * PATIENT APPOINTMENT REMINDER EMAIL
     * ============================================================
     */

    public void sendAppointmentReminder(
            Appointment appointment) {

        /*
         * Email is optional.
         */
        if (appointment.getEmail() == null
                || appointment.getEmail().trim().isEmpty()) {

            System.out.println(
                    "No patient email provided. " +
                    "Appointment reminder email skipped."
            );

            return;
        }


        String html = """

                <div style="
                    font-family:Arial,sans-serif;
                    max-width:700px;
                    margin:auto;
                    padding:25px;
                    border:1px solid #e5e7eb;
                    border-radius:12px;
                ">

                    <h2 style="color:#f59e0b;">
                        ⏰ Appointment Reminder
                    </h2>

                    <p>
                        Hello <b>%s</b>,
                    </p>

                    <p>
                        This is a reminder for your upcoming
                        consultation with <b>Karna Clinic</b>.
                    </p>

                    <hr>

                    <h3>Appointment Details</h3>

                    <p>
                        <b>Appointment ID:</b> %s
                    </p>

                    <p>
                        <b>Doctor:</b> %s
                    </p>

                    <p>
                        <b>Specialization:</b> %s
                    </p>

                    <p>
                        <b>Date:</b> %s
                    </p>

                    <p>
                        <b>Time:</b> %s
                    </p>

                    <br>

                    %s

                    <p>
                        Please join the consultation
                        <b>
                            5 minutes before your scheduled appointment.
                        </b>
                    </p>

                    <hr>

                    <p>
                        Thank you,<br>
                        <b>Karna Clinic</b>
                    </p>

                </div>

                """.formatted(

                appointment.getFullName(),

                appointment.getAppointmentId(),

                appointment.getDoctorName(),

                appointment.getSpecialization(),

                appointment.getAppointmentDate(),

                appointment.getSlot(),

                buildMeetingSectionHtml(appointment, false)
        );


        sendEmail(

                appointment.getEmail(),

                appointment.getFullName(),

                "⏰ Appointment Reminder - Karna Clinic",

                html
        );
    }


    /*
     * ============================================================
     * ADMIN APPOINTMENT REMINDER EMAIL
     * ============================================================
     */

    public void sendAdminAppointmentReminder(
            Appointment appointment) {

        String patientEmail =
                appointment.getEmail();


        if (patientEmail == null
                || patientEmail.trim().isEmpty()) {

            patientEmail = "Not provided";
        }


        String html = """

                <div style="
                    font-family:Arial,sans-serif;
                    max-width:700px;
                    margin:auto;
                    padding:25px;
                    border:1px solid #e5e7eb;
                    border-radius:12px;
                ">

                    <h2 style="color:#f59e0b;">
                        ⏰ Upcoming Appointment Reminder
                    </h2>

                    <p>
                        An appointment is scheduled in approximately
                        <b>30 minutes</b>.
                    </p>

                    <hr>

                    <p>
                        <b>Patient:</b> %s
                    </p>

                    <p>
                        <b>Phone:</b> %s
                    </p>

                    <p>
                        <b>Email:</b> %s
                    </p>

                    <p>
                        <b>Doctor:</b> %s
                    </p>

                    <p>
                        <b>Specialization:</b> %s
                    </p>

                    <p>
                        <b>Date:</b> %s
                    </p>

                    <p>
                        <b>Time:</b> %s
                    </p>

                    <p>
                        <b>Appointment ID:</b> %s
                    </p>

                    %s

                    <br><br>

                    <p>
                        Please be available 5 minutes before
                        the scheduled consultation.
                    </p>

                    <hr>

                    <p>
                        <b>Karna Clinic Admin</b>
                    </p>

                </div>

                """.formatted(

                appointment.getFullName(),

                appointment.getPhone(),

                patientEmail,

                appointment.getDoctorName(),

                appointment.getSpecialization(),

                appointment.getAppointmentDate(),

                appointment.getSlot(),

                appointment.getAppointmentId(),

                buildMeetingSectionHtml(appointment, true)
        );


        /*
         * Admin email should still be sent even if
         * patient's email is empty.
         */
        sendEmail(

                adminEmail,

                "Karna Clinic Admin",

                "⏰ Upcoming Appointment Reminder",

                html
        );
    }

    /**
     * Dispatches patient and admin emails containing the verified Google Meet link once
     * Calendar event provisioning reaches {@code READY}. Refuses to send if the appointment
     * does not yet have a valid {@code https://meet.google.com/...} URL.
     */
    public void sendMeetingLinkReady(Appointment appointment) {
        sendMeetingLinkReadyTracked(appointment);
    }

    /**
     * Tracked email delivery returning {@code true} only when all attempted Brevo email
     * posts returned 2xx. Never swallows HTTP failures as false successes (GM-CR-04).
     */
    public boolean sendMeetingLinkReadyTracked(Appointment appointment) {
        if (!meetingAccessService.hasJoinableMeeting(appointment)) {
            System.out.println(
                    "Meeting-ready email skipped: no verified Google Meet link for "
                            + (appointment != null ? appointment.getAppointmentId() : "null"));
            return false;
        }
        boolean patientOk = true;
        if (appointment.getEmail() != null && !appointment.getEmail().trim().isEmpty()) {
            String html = buildMeetingReadyPatientHtml(appointment);
            patientOk = sendEmailChecked(
                    appointment.getEmail(),
                    appointment.getFullName(),
                    "Appointment Confirmed - Karna Clinic",
                    html);
        }
        boolean adminOk = true;
        if (adminEmail != null && !adminEmail.trim().isEmpty()) {
            String adminHtml = buildMeetingReadyAdminHtml(appointment);
            adminOk = sendEmailChecked(
                    adminEmail,
                    "Karna Clinic Admin",
                    "New Appointment Booked",
                    adminHtml);
        }
        return patientOk && adminOk;
    }

    private String buildMeetingReadyPatientHtml(Appointment appointment) {
        return """
                <div style="font-family:Arial,sans-serif;max-width:700px;margin:auto;padding:25px;border:1px solid #e5e7eb;border-radius:12px;">
                    <h2 style="color:#16a34a;">Appointment Confirmed</h2>
                    <p>Hello <b>%s</b>,</p>
                    <p>Thank you for booking your consultation with <b>Karna Clinic</b>.</p>
                    <hr>
                    <p><b>Appointment ID:</b> %s</p>
                    <p><b>Doctor:</b> %s</p>
                    <p><b>Specialization:</b> %s</p>
                    <p><b>Date:</b> %s</p>
                    <p><b>Time:</b> %s</p>
                    <br>
                    %s
                    <hr>
                    <p>Thank you,<br><b>Karna Clinic</b></p>
                </div>
                """.formatted(
                appointment.getFullName(),
                appointment.getAppointmentId(),
                appointment.getDoctorName(),
                appointment.getSpecialization(),
                appointment.getAppointmentDate(),
                appointment.getSlot(),
                buildMeetingSectionHtml(appointment, false));
    }

    private String buildMeetingReadyAdminHtml(Appointment appointment) {
        String patientEmail = (appointment.getEmail() == null || appointment.getEmail().trim().isEmpty())
                ? "Not provided"
                : appointment.getEmail();
        return """
                <div style="font-family:Arial,sans-serif;max-width:700px;margin:auto;padding:25px;border:1px solid #e5e7eb;border-radius:12px;">
                    <h2 style="color:#16a34a;">New Appointment Booked</h2>
                    <hr>
                    <p><b>Patient:</b> %s</p>
                    <p><b>Doctor:</b> %s</p>
                    <p><b>Date:</b> %s</p>
                    <p><b>Time:</b> %s</p>
                    <p><b>Email:</b> %s</p>
                    <p><b>Appointment ID:</b> %s</p>
                    %s
                    <hr>
                    <p><b>Karna Clinic Admin</b></p>
                </div>
                """.formatted(
                appointment.getFullName(),
                appointment.getDoctorName(),
                appointment.getAppointmentDate(),
                appointment.getSlot(),
                patientEmail,
                appointment.getAppointmentId(),
                buildMeetingSectionHtml(appointment, true));
    }

    /**
     * Non-blocking email notice to the patient after an admin-reviewed doctor reassignment.
     * Escapes all interpolated display strings to prevent HTML injection.
     */
    public boolean sendAppointmentReassignedPatient(Appointment appointment, String previousDoctorName) {
        if (appointment == null || appointment.getEmail() == null || appointment.getEmail().isBlank()) {
            return false;
        }
        String html = """
                <div style="font-family:Arial,sans-serif;max-width:700px;margin:auto;padding:25px;border:1px solid #e5e7eb;border-radius:12px;">
                    <h2 style="color:#16a34a;">Appointment Doctor Updated</h2>
                    <p>Hello <b>%s</b>,</p>
                    <p>Your upcoming Karna Clinic consultation has been updated to a new consulting doctor. Your date, time, and payment remain unchanged.</p>
                    <hr>
                    <p><b>Appointment ID:</b> %s</p>
                    <p><b>Previous Doctor:</b> %s</p>
                    <p><b>New Doctor:</b> %s</p>
                    <p><b>Specialization:</b> %s</p>
                    <p><b>Date:</b> %s</p>
                    <p><b>Time:</b> %s</p>
                    %s
                    <hr>
                    <p>Thank you,<br><b>Karna Clinic</b></p>
                </div>
                """.formatted(
                escapeHtml(appointment.getFullName()),
                escapeHtml(appointment.getAppointmentId()),
                escapeHtml(previousDoctorName),
                escapeHtml(appointment.getDoctorName()),
                escapeHtml(appointment.getSpecialization()),
                escapeHtml(String.valueOf(appointment.getAppointmentDate())),
                escapeHtml(appointment.getSlot()),
                buildMeetingSectionHtml(appointment, false));
        try {
            return sendEmailChecked(
                    appointment.getEmail().trim(),
                    appointment.getFullName(),
                    "Doctor Updated for Your Appointment - Karna Clinic",
                    html);
        } catch (Exception ex) {
            return false;
        }
    }

    /** Non-blocking email notice to the newly assigned doctor after reassignment. */
    public boolean sendAppointmentReassignedDoctor(
            Appointment appointment,
            com.karnaclinic.entity.Doctor targetDoctor) {
        if (appointment == null || targetDoctor == null
                || targetDoctor.getEmail() == null || targetDoctor.getEmail().isBlank()) {
            return false;
        }
        String html = """
                <div style="font-family:Arial,sans-serif;max-width:700px;margin:auto;padding:25px;border:1px solid #e5e7eb;border-radius:12px;">
                    <h2 style="color:#16a34a;">Appointment Assigned to You</h2>
                    <p>Hello <b>%s</b>,</p>
                    <p>An upcoming Karna Clinic consultation has been reassigned to your schedule.</p>
                    <hr>
                    <p><b>Appointment ID:</b> %s</p>
                    <p><b>Patient:</b> %s</p>
                    <p><b>Date:</b> %s</p>
                    <p><b>Time:</b> %s</p>
                    %s
                    <hr>
                    <p><b>Karna Clinic Admin</b></p>
                </div>
                """.formatted(
                escapeHtml(targetDoctor.getFullName()),
                escapeHtml(appointment.getAppointmentId()),
                escapeHtml(appointment.getFullName()),
                escapeHtml(String.valueOf(appointment.getAppointmentDate())),
                escapeHtml(appointment.getSlot()),
                buildMeetingSectionHtml(appointment, true));
        try {
            return sendEmailChecked(
                    targetDoctor.getEmail().trim(),
                    targetDoctor.getFullName(),
                    "Upcoming Appointment Reassigned - Karna Clinic",
                    html);
        } catch (Exception ex) {
            return false;
        }
    }

}