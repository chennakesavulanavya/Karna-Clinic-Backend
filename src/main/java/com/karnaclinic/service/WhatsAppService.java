package com.karnaclinic.service;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.*;
import org.springframework.stereotype.Service;
import org.springframework.web.client.RestTemplate;

import com.karnaclinic.entity.Appointment;
import com.karnaclinic.entity.Prescription;

@Service
public class WhatsAppService {

	@Value("${whatsapp.api.url}")
	private String whatsappApiUrl;

	@Value("${whatsapp.phone.number.id}")
	private String phoneNumberId;

	@Value("${whatsapp.access.token}")
	private String accessToken;

	@Value("${admin.whatsapp.number.1}")
	private String adminNumber1;

	@Value("${admin.whatsapp.number.2}")
	private String adminNumber2;

	@Value("${WHATSAPP_TEMPLATE_ADMIN_APPOINTMENT}")
	private String adminAppointmentTemplateName;
	
	@Value("${WHATSAPP_TEMPLATE_APPOINTMENT}")
	private String appointmentTemplateName;
	
	@Value("${WHATSAPP_TEMPLATE_PRESCRIPTION}")
	private String prescriptionTemplateName;
	
	@Value("${WHATSAPP_TEMPLATE_REMINDER}")
	private String reminderTemplateName;

	@Value("${WHATSAPP_TEMPLATE_ADMIN_REMINDER}")
	private String adminReminderTemplateName;

	@Value("${FRONTEND_PUBLIC_URL}")
	private String frontendPublicUrl;

	private final RestTemplate restTemplate;

	public WhatsAppService(RestTemplate restTemplate) {
		this.restTemplate = restTemplate;
	}

	private void sendMessage(String phone, String message) {

		try {

			phone = formatPhone(phone);

			String url = whatsappApiUrl + "/" + phoneNumberId + "/messages";

			HttpHeaders headers = new HttpHeaders();

			headers.setContentType(MediaType.APPLICATION_JSON);

			headers.setBearerAuth(accessToken);

			Map<String, Object> text = new HashMap<>();

			text.put("body", message);

			Map<String, Object> body = new HashMap<>();

			body.put("messaging_product", "whatsapp");

			body.put("to", phone);

			body.put("type", "text");

			body.put("text", text);

			HttpEntity<Map<String, Object>> request = new HttpEntity<>(body, headers);

			ResponseEntity<String> response = restTemplate.postForEntity(url, request, String.class);

			System.out.println("====================================");
			System.out.println("WhatsApp Message Sent Successfully");
			System.out.println("To      : " + phone);
			System.out.println("Status  : " + response.getStatusCode());
			System.out.println("Response: " + response.getBody());
			System.out.println("====================================");

		} catch (Exception e) {

			System.err.println("====================================");
			System.err.println("WhatsApp Message Failed");
			System.err.println("To      : " + phone);
			System.err.println("Reason  : " + e.getMessage());
			System.err.println("====================================");

		}

	}
	
	private void sendPrescriptionTemplateMessage(
	        String phone,
	        String patientName,
	        String appointmentId,
	        String prescriptionUrl) {

	    try {

	        phone = formatPhone(phone);

	        String url =
	                whatsappApiUrl
	                        + "/"
	                        + phoneNumberId
	                        + "/messages";

	        HttpHeaders headers = new HttpHeaders();

	        headers.setContentType(MediaType.APPLICATION_JSON);
	        headers.setBearerAuth(accessToken);

	        /*
	         * =====================================================
	         * BODY PARAMETERS
	         * =====================================================
	         *
	         * {{1}} = Patient name
	         * {{2}} = Appointment ID
	         * {{3}} = Prescription URL
	         */

	        Map<String, Object> patientParameter =
	                new HashMap<>();

	        patientParameter.put(
	                "type",
	                "text"
	        );

	        patientParameter.put(
	                "text",
	                patientName
	        );

	        Map<String, Object> appointmentParameter =
	                new HashMap<>();

	        appointmentParameter.put(
	                "type",
	                "text"
	        );

	        appointmentParameter.put(
	                "text",
	                appointmentId
	        );

	        Map<String, Object> urlParameter =
	                new HashMap<>();

	        urlParameter.put(
	                "type",
	                "text"
	        );

	        urlParameter.put(
	                "text",
	                prescriptionUrl
	        );

	        Map<String, Object> bodyComponent =
	                new HashMap<>();

	        bodyComponent.put(
	                "type",
	                "body"
	        );

	        bodyComponent.put(
	                "parameters",
	                List.of(
	                        patientParameter,
	                        appointmentParameter,
	                        urlParameter
	                )
	        );

	        /*
	         * =====================================================
	         * TEMPLATE
	         * =====================================================
	         */

	        Map<String, Object> template =
	                new HashMap<>();

	        template.put(
	                "name",
	                prescriptionTemplateName
	        );

	        Map<String, String> language =
	                new HashMap<>();

	        language.put(
	                "code",
	                "en"
	        );

	        template.put(
	                "language",
	                language
	        );

	        template.put(
	                "components",
	                List.of(bodyComponent)
	        );

	        /*
	         * =====================================================
	         * FINAL WHATSAPP REQUEST
	         * =====================================================
	         */

	        Map<String, Object> body =
	                new HashMap<>();

	        body.put(
	                "messaging_product",
	                "whatsapp"
	        );

	        body.put(
	                "to",
	                phone
	        );

	        body.put(
	                "type",
	                "template"
	        );

	        body.put(
	                "template",
	                template
	        );

	        HttpEntity<Map<String, Object>> request =
	                new HttpEntity<>(
	                        body,
	                        headers
	                );

	        ResponseEntity<String> response =
	                restTemplate.postForEntity(
	                        url,
	                        request,
	                        String.class
	                );

	        System.out.println(
	                "===================================="
	        );

	        System.out.println(
	                "Prescription WhatsApp Sent"
	        );

	        System.out.println(
	                "Template : "
	                        + prescriptionTemplateName
	        );

	        System.out.println(
	                "Patient  : "
	                        + patientName
	        );

	        System.out.println(
	                "Phone    : "
	                        + phone
	        );

	        System.out.println(
	                "URL      : "
	                        + prescriptionUrl
	        );

	        System.out.println(
	                "Status   : "
	                        + response.getStatusCode()
	        );

	        System.out.println(
	                "Response : "
	                        + response.getBody()
	        );

	        System.out.println(
	                "===================================="
	        );

	    } catch (Exception e) {

	        System.err.println(
	                "===================================="
	        );

	        System.err.println(
	                "Prescription WhatsApp Failed"
	        );

	        System.err.println(
	                "Patient : "
	                        + patientName
	        );

	        System.err.println(
	                "Phone   : "
	                        + phone
	        );

	        System.err.println(
	                "Reason  : "
	                        + e.getMessage()
	        );

	        System.err.println(
	                "===================================="
	        );
	    }
	}
	
	private void sendTemplateMessage(
	        String phone,
	        String templateName,
	        List<String> parameters) {

	    try {

	        phone = formatPhone(phone);

	        String url = whatsappApiUrl + "/" + phoneNumberId + "/messages";

	        HttpHeaders headers = new HttpHeaders();

	        headers.setContentType(MediaType.APPLICATION_JSON);
	        headers.setBearerAuth(accessToken);

	        /*
	         * BODY PARAMETERS
	         *
	         * {{1}} = Patient name
	         * {{2}} = Appointment ID
	         * {{3}} = Doctor
	         * {{4}} = Specialization
	         * {{5}} = Date
	         * {{6}} = Time
	         * {{7}} = Meeting link
	         */

	        List<Map<String, Object>> bodyParameters = parameters.stream()
	                .map(parameter -> {
	                    Map<String, Object> item = new HashMap<>();
	                    item.put("type", "text");
	                    item.put("text", parameter);
	                    return item;
	                })
	                .toList();

	        Map<String, Object> bodyComponent = new HashMap<>();

	        bodyComponent.put("type", "body");
	        bodyComponent.put("parameters", bodyParameters);

	        Map<String, Object> template = new HashMap<>();

	        template.put("name", templateName);

	        Map<String, String> language = new HashMap<>();
	        language.put("code", "en");

	        template.put("language", language);
	        template.put("components", List.of(bodyComponent));

	        Map<String, Object> body = new HashMap<>();

	        body.put("messaging_product", "whatsapp");
	        body.put("to", phone);
	        body.put("type", "template");
	        body.put("template", template);

	        HttpEntity<Map<String, Object>> request =
	                new HttpEntity<>(body, headers);

	        ResponseEntity<String> response =
	                restTemplate.postForEntity(
	                        url,
	                        request,
	                        String.class
	                );

	        System.out.println("====================================");
	        System.out.println("WhatsApp Template API Request Accepted");
	        System.out.println("Template : " + templateName);
	        System.out.println("To       : " + phone);
	        System.out.println("Status   : " + response.getStatusCode());
	        System.out.println("Response : " + response.getBody());
	        System.out.println("====================================");

	    } catch (Exception e) {

	        System.err.println("====================================");
	        System.err.println("WhatsApp Template Message Failed");
	        System.err.println("To      : " + phone);
	        System.err.println("Template: " + templateName);
	        System.err.println("Reason  : " + e.getMessage());
	        System.err.println("====================================");
	    }
	}

	private String formatPhone(String phone) {

		if (phone == null)
			return "";

		phone = phone.replace("+", "").replace(" ", "").replace("-", "").trim();

		if (phone.startsWith("91") && phone.length() == 12) {

			return phone;

		}

		if (phone.length() == 10) {

			return "91" + phone;

		}

		return phone;

	}

	/*
	 * PATIENT BOOKING MESSAGE
	 */

	/*
	 * PATIENT BOOKING MESSAGE
	 */
	public void sendAppointmentConfirmation(Appointment appointment) {

	    if (appointment.getPhone() == null ||
	            appointment.getPhone().isBlank()) {

	        System.out.println(
	                "WhatsApp appointment confirmation skipped: patient phone is missing."
	        );

	        return;
	    }

	    List<String> parameters = List.of(

	            appointment.getFullName(),

	            appointment.getAppointmentId(),

	            appointment.getDoctorName(),

	            appointment.getSpecialization(),

	            String.valueOf(appointment.getAppointmentDate()),

	            appointment.getSlot(),

	            appointment.getMeetingLink()
	    );

	    sendTemplateMessage(
	            appointment.getPhone(),
	            appointmentTemplateName,
	            parameters
	    );
	}

	/*
	 * ADMIN APPOINTMENT ALERT
	 */
	public void sendAdminAppointmentAlert(Appointment appointment) {

	    List<String> parameters = List.of(

	            appointment.getFullName(),

	            appointment.getPhone(),

	            appointment.getEmail(),

	            appointment.getDoctorName(),

	            String.valueOf(appointment.getAppointmentDate()),

	            appointment.getSlot(),

	            appointment.getAppointmentId(),

	            appointment.getMeetingLink()
	    );

	    /*
	     * Send to Admin WhatsApp #1
	     */
	    sendTemplateMessage(
	            adminNumber1,
	            adminAppointmentTemplateName,
	            parameters
	    );

	    /*
	     * Send to Admin WhatsApp #2
	     */
	    sendTemplateMessage(
	            adminNumber2,
	            adminAppointmentTemplateName,
	            parameters
	    );
	}
	
	/*
	 * ============================================================
	 * PRESCRIPTION PDF WHATSAPP MESSAGE
	 * ============================================================
	 */

	public void sendPrescriptionReady(Prescription prescription) {

	    if (prescription == null) {

	        System.out.println(
	                "WhatsApp prescription skipped: prescription is null."
	        );

	        return;
	    }

	    if (prescription.getPatientPhone() == null ||
	            prescription.getPatientPhone().isBlank()) {

	        System.out.println(
	                "WhatsApp prescription skipped: patient phone is missing."
	        );

	        return;
	    }

	    try {

	        String phone =
	                formatPhone(prescription.getPatientPhone());

	        /*
	         * =====================================================
	         * FRONTEND PRESCRIPTION PAGE
	         * =====================================================
	         *
	         * Example:
	         *
	         * https://proofing-viselike-outflank.ngrok-free.dev
	         * /prescription/view/80
	         */

	        String prescriptionUrl =
	                frontendPublicUrl
	                        + "/prescription/view/"
	                        + prescription.getAppointmentId();

	        sendPrescriptionTemplateMessage(
	                phone,
	                prescription.getPatientName(),
	                prescription.getAppointmentId(),
	                prescriptionUrl
	        );

	    } catch (Exception e) {

	        System.err.println(
	                "WhatsApp prescription failed: "
	                        + e.getMessage()
	        );

	    }
	}
	
	
	/*
	 * ============================================================
	 * APPOINTMENT REMINDER - PATIENT
	 * ============================================================
	 */
	public void sendAppointmentReminder(Appointment appointment) {

	    if (appointment == null) {

	        System.out.println(
	                "WhatsApp reminder skipped: appointment is null."
	        );

	        return;
	    }

	    if (appointment.getPhone() == null ||
	            appointment.getPhone().isBlank()) {

	        System.out.println(
	                "WhatsApp reminder skipped: patient phone is missing."
	        );

	        return;
	    }

	    List<String> parameters = List.of(

	            appointment.getFullName(),

	            appointment.getAppointmentId(),

	            appointment.getDoctorName(),

	            appointment.getSpecialization(),

	            String.valueOf(
	                    appointment.getAppointmentDate()
	            ),

	            appointment.getSlot(),

	            appointment.getMeetingLink()
	    );

	    sendTemplateMessage(

	            appointment.getPhone(),

	            reminderTemplateName,

	            parameters

	    );

	    System.out.println(
	            "Patient appointment reminder WhatsApp processed."
	    );
	}


	/*
	 * ============================================================
	 * APPOINTMENT REMINDER - ADMIN
	 * ============================================================
	 */
	public void sendAdminAppointmentReminder(Appointment appointment) {

	    if (appointment == null) {

	        System.out.println(
	                "Admin WhatsApp reminder skipped: appointment is null."
	        );

	        return;
	    }

	    List<String> parameters = List.of(

	            appointment.getFullName(),

	            appointment.getPhone(),

	            appointment.getEmail(),

	            appointment.getDoctorName(),

	            String.valueOf(
	                    appointment.getAppointmentDate()
	            ),

	            appointment.getSlot(),

	            appointment.getAppointmentId(),

	            appointment.getMeetingLink()
	    );

	    /*
	     * Admin WhatsApp #1
	     */
	    sendTemplateMessage(

	            adminNumber1,

	            adminReminderTemplateName,

	            parameters

	    );

	    /*
	     * Admin WhatsApp #2
	     */
	    sendTemplateMessage(

	            adminNumber2,

	            adminReminderTemplateName,

	            parameters

	    );

	    System.out.println(
	            "Admin appointment reminder WhatsApp processed."
	    );
	}

}