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

	@Value("${FRONTEND_URL}")
	private String frontendUrl;

	private void sendEmail(String toEmail, String toName, String subject, String htmlContent) {

		try {

			RestTemplate restTemplate = new RestTemplate();

			HttpHeaders headers = new HttpHeaders();

			headers.setContentType(MediaType.APPLICATION_JSON);

			headers.set("api-key", brevoApiKey);

			Map<String, Object> body = new HashMap<>();

			body.put("sender", Map.of("name", "Karna Clinic", "email", "sravsvr2023@gmail.com"));

			body.put("to", new Object[] { Map.of("email", toEmail, "name", toName) });

			body.put("subject", subject);

			body.put("htmlContent", htmlContent);

			restTemplate.postForEntity(

					"https://api.brevo.com/v3/smtp/email",

					new HttpEntity<>(body, headers),

					String.class

			);

			System.out.println("Email sent successfully");

		} catch (Exception e) {

			e.printStackTrace();

		}

	}

	/*
	 * |-------------------------------------------------------------------------- |
	 * APPOINTMENT CONFIRMATION EMAIL
	 * |--------------------------------------------------------------------------
	 */

	public void sendAppointmentConfirmation(Appointment appointment) {

		String html = """

				<div style="font-family:Arial,sans-serif;
				            max-width:700px;
				            margin:auto;
				            padding:25px;
				            border:1px solid #e5e7eb;
				            border-radius:12px;">

				    <h2 style="color:#16a34a;">
				        ✅ Appointment Confirmed
				    </h2>

				    <p>
				        Hello <b>%s</b>,
				    </p>

				    <p>
				        Thank you for booking your consultation with
				        <b>Karna Clinic</b>.
				    </p>

				    <hr>

				    <h3>Appointment Details</h3>

				    <table style="width:100%%;border-collapse:collapse;">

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
				        Online Consultation Link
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
				            font-weight:bold;">

				        Join Consultation

				    </a>

				    <br><br>

				    <p>
				        Meeting Link:
				    </p>

				    <p>
				        <a href="%s">%s</a>
				    </p>

				    <hr>

				    <h3>Important Instructions</h3>

				    <ul>

				        <li>Join the meeting 5 minutes before your appointment.</li>

				        <li>Keep your Appointment ID handy.</li>

				        <li>Ensure your microphone and camera are working.</li>

				        <li>If you are unable to join, contact Karna Clinic.</li>

				    </ul>

				    <br>

				    <p>
				        Thank you,
				        <br>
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
	 * |-------------------------------------------------------------------------- |
	 * ADMIN NEW APPOINTMENT EMAIL
	 * |--------------------------------------------------------------------------
	 */

	public void sendAdminNotification(Appointment appointment) {

		String html = """

				<h2>📅 New Appointment Booked</h2>

				<hr>

				<p><b>Patient :</b> %s</p>

				<p><b>Doctor :</b> %s</p>

				<p><b>Date :</b> %s</p>

				<p><b>Time :</b> %s</p>

				<p><b>Phone :</b> %s</p>

				<p><b>Email :</b> %s</p>

				<p><b>Appointment ID :</b> %s</p>

				<p><b>Meeting Link :</b></p>

				<a href="%s">%s</a>

				<br><br>

				Please be available 5 minutes before the consultation.

				""".formatted(

				appointment.getFullName(),

				appointment.getDoctorName(),

				appointment.getAppointmentDate(),

				appointment.getSlot(),

				appointment.getPhone(),

				appointment.getEmail(),

				appointment.getAppointmentId(),

				appointment.getMeetingLink(),

				appointment.getMeetingLink()

		);

		sendEmail(

				adminEmail,

				"Karna Clinic Admin",

				"New Appointment Booked",

				html

		);

	}

	/*
	 * |-------------------------------------------------------------------------- |
	 * PRESCRIPTION EMAIL
	 * |--------------------------------------------------------------------------
	 */

	public void sendPrescriptionEmail(Prescription prescription) {

		String prescriptionLink = frontendUrl + "/prescription/view/" + prescription.getAppointmentId();

		String html = """


				<h2 style="color:#16a34a">
				Your Prescription is Ready
				</h2>


				<p>Hello <b>%s</b></p>


				<p>
				Your doctor has completed your consultation.
				</p>


				<p>
				Appointment ID : <b>%s</b>
				</p>


				<a href="%s"
				style="
				background:#2563eb;
				color:white;
				padding:12px 20px;
				border-radius:8px;
				text-decoration:none;">


				View Prescription


				</a>


				<br><br>


				<p>
				Thank you,<br>
				<b>Karna Clinic</b>
				</p>



				""".formatted(

				prescription.getPatientName(),

				prescription.getAppointmentId(),

				prescriptionLink

		);

		sendEmail(

				prescription.getPatientEmail(),

				prescription.getPatientName(),

				"Your Karna Clinic Prescription",

				html

		);

	}

	public void sendPrescriptionEmailWithPdf(String email, String patientName, String appointmentId, byte[] pdf) {

		String prescriptionLink = frontendUrl + "/prescription/view/" + appointmentId;

		String encoded = Base64.getEncoder().encodeToString(pdf);

		Object attachment = Map.of(

				"name", "Karna-Clinic-Prescription.pdf",

				"content", encoded

		);

		String html = """

				<h2>Your Prescription is Ready</h2>


				<p>Hello <b>%s</b></p>


				<p>
				Appointment ID : %s
				</p>


				<a href="%s">
				View Prescription
				</a>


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

	private void sendEmailWithAttachment(String email, String name, String subject, String html, Object attachment) {

		try {

			RestTemplate restTemplate = new RestTemplate();

			HttpHeaders headers = new HttpHeaders();

			headers.setContentType(MediaType.APPLICATION_JSON);

			headers.set("api-key", brevoApiKey);

			Map<String, Object> body = new HashMap<>();

			body.put("sender", Map.of("name", "Karna Clinic", "email", "sravsvr2023@gmail.com"));

			body.put("to", new Object[] { Map.of("email", email, "name", name) });

			body.put("subject", subject);

			body.put("htmlContent", html);

			body.put("attachment", new Object[] { attachment });

			restTemplate.postForEntity(

					"https://api.brevo.com/v3/smtp/email",

					new HttpEntity<>(body, headers),

					String.class

			);

		} catch (Exception e) {

			e.printStackTrace();

		}

	}
	
	/*
	 * ============================================================
	 * PATIENT APPOINTMENT REMINDER EMAIL
	 * ============================================================
	 */
	public void sendAppointmentReminder(Appointment appointment) {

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
	                    <b>5 minutes before your scheduled appointment.</b>
	                </p>

	                <p>
	                    Meeting Link:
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
	public void sendAdminAppointmentReminder(Appointment appointment) {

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

	            appointment.getEmail(),

	            appointment.getDoctorName(),

	            appointment.getAppointmentDate(),

	            appointment.getSlot(),

	            appointment.getAppointmentId(),

	            appointment.getMeetingLink(),

	            appointment.getMeetingLink()
	    );

	    sendEmail(

	            adminEmail,

	            "Karna Clinic Admin",

	            "⏰ Upcoming Appointment Reminder",

	            html

	    );
	}

}