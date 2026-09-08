package com.karnaclinic.service;

import java.util.Base64;
import java.util.HashMap;
import java.util.Map;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Service;
import org.springframework.web.client.RestTemplate;

import com.karnaclinic.entity.Appointment;
import com.karnaclinic.entity.Prescription;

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
    @Value("${FRONTEND_URL}")
    private String frontendUrl;


    /*
     * ============================================================
     * COMMON EMAIL METHOD
     * ============================================================
     */

    private void sendEmail(
            String toEmail,
            String toName,
            String subject,
            String htmlContent) {

        /*
         * EMAIL IS OPTIONAL FOR PATIENTS
         *
         * If email is null or empty, simply skip Brevo.
         * This prevents:
         *
         * 400 Bad Request
         * "email is missing"
         */
        if (toEmail == null || toEmail.trim().isEmpty()) {

            System.out.println(
                    "Patient email not provided. Email notification skipped."
            );

            return;
        }

        try {

            RestTemplate restTemplate = new RestTemplate();

            HttpHeaders headers = new HttpHeaders();

            headers.setContentType(MediaType.APPLICATION_JSON);

            headers.set("api-key", brevoApiKey);

            Map<String, Object> body = new HashMap<>();

            body.put(
                    "sender",
                    Map.of(
                            "name",
                            "Karna Clinic",
                            "email",
                            "sravsvr2023@gmail.com"
                    )
            );

            body.put(
                    "to",
                    new Object[]{
                            Map.of(
                                    "email",
                                    toEmail,
                                    "name",
                                    toName != null ? toName : "Patient"
                            )
                    }
            );

            body.put("subject", subject);

            body.put("htmlContent", htmlContent);

            restTemplate.postForEntity(
                    "https://api.brevo.com/v3/smtp/email",
                    new HttpEntity<>(body, headers),
                    String.class
            );

            System.out.println(
                    "Email sent successfully to: " + toEmail
            );

        } catch (Exception e) {

            /*
             * Email failure should NOT break appointment creation.
             */
            System.err.println(
                    "Email sending failed for: " + toEmail
            );

            e.printStackTrace();
        }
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

                    <h3 style="color:#2563eb;">
                        Online Consultation
                    </h3>

                    <p>
                        Join your consultation using the button below.
                    </p>

                    <a href="%s"
                       style="
                            display:inline-block;
                            padding:14px 24px;
                            background:#2563eb;
                            color:white;
                            text-decoration:none;
                            border-radius:8px;
                            font-weight:bold;
                       ">

                        Join Consultation

                    </a>

                    <br><br>

                    <p>
                        <b>Meeting Link:</b>
                    </p>

                    <p>
                        <a href="%s">%s</a>
                    </p>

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

                appointment.getMeetingLink(),

                appointment.getMeetingLink(),

                appointment.getMeetingLink()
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

                    <p>
                        <b>Meeting Link:</b>
                    </p>

                    <a href="%s">%s</a>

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

                appointment.getMeetingLink(),

                appointment.getMeetingLink()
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

    public void sendPrescriptionEmail(
            Prescription prescription) {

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

        /*
         * IMPORTANT:
         *
         * This uses the actual Karna Clinic domain.
         *
         * Example:
         *
         * https://karnaclinic.com/prescription/view/87
         *
         * Make sure FRONTEND_URL is:
         *
         * https://karnaclinic.com
         */
        String prescriptionLink =
                frontendUrl
                + "/prescription/view/"
                + prescription.getAppointmentId();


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
                    new RestTemplate();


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
                            "sravsvr2023@gmail.com"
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

                    <a href="%s"
                       style="
                           display:inline-block;
                           padding:14px 24px;
                           background:#2563eb;
                           color:white;
                           text-decoration:none;
                           border-radius:8px;
                           font-weight:bold;
                       ">

                        Join Consultation

                    </a>

                    <br><br>

                    <p>
                        Please join the consultation
                        <b>
                            5 minutes before your scheduled appointment.
                        </b>
                    </p>

                    <p>
                        <b>Meeting Link:</b>
                        <br>
                        <a href="%s">%s</a>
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

                appointment.getMeetingLink(),

                appointment.getMeetingLink(),

                appointment.getMeetingLink()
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

                    <p>
                        <b>Meeting Link:</b>
                    </p>

                    <a href="%s">%s</a>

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

                appointment.getMeetingLink(),

                appointment.getMeetingLink()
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

}