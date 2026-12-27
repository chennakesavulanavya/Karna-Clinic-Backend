package com.karnaclinic.service;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Service;
import org.springframework.web.client.RestTemplate;

import com.karnaclinic.entity.Appointment;
import com.karnaclinic.entity.Prescription;

/**
 * Outbound notification service integrating Meta's WhatsApp Cloud API
 * ({@code <whatsapp.api.url>/<phoneNumberId>/messages}).
 *
 * <p>Architectural role: Sends approved WhatsApp template messages for appointment
 * confirmations, admin booking alerts, prescription-ready links, and scheduled reminders.
 * Unlike {@code EmailService}, this class properly injects the shared {@link RestTemplate}
 * bean provided by {@code WebConfig}.</p>
 *
 * <p><b>Key implementation notes:</b></p>
 * <ul>
 *   <li>{@link #safeValue} replaces {@code null}/blank strings with {@code "Not provided"}
 *       to avoid Meta Graph API error {@code 131008} (empty template parameter).</li>
 *   <li>{@link #formatPhone} normalizes 10-digit Indian phone numbers by prepending
 *       country code {@code "91"} after stripping {@code +}, spaces, and hyphens.</li>
 *   <li>{@link #sendMessage} (free-form text) is private and unused; all active flows use
 *       pre-approved templates required by WhatsApp Business messaging policy outside the
 *       24-hour customer service window.</li>
 *   <li>Logs recipient phone numbers, template parameters, and API response bodies to
 *       {@code System.out}/{@code System.err} (PII logging concern).</li>
 *   <li>Delivery exceptions are caught locally so WhatsApp outages never roll back
 *       appointments or prescriptions.</li>
 * </ul>
 */
@Service
public class WhatsAppService {

    @Value("${whatsapp.api.url}")
    private String whatsappApiUrl;

    @Value("${whatsapp.phone.number.id}")
    private String phoneNumberId;

    @Value("${whatsapp.access.token}")
    private String accessToken;

    @Value("${admin.whatsapp.number.1:}")
    private String adminNumber1;

    @Value("${admin.whatsapp.number.2:}")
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
    private final MeetingAccessService meetingAccessService;

    public WhatsAppService(RestTemplate restTemplate, MeetingAccessService meetingAccessService) {
        this.restTemplate = restTemplate;
        this.meetingAccessService = meetingAccessService;
    }

    /**
     * Returns the Google Meet URL only when {@code meetingStatus == READY} and the URL passes
     * strict {@code https://meet.google.com/} validation; otherwise returns honest pending copy
     * so templates never send broken or non-Google links.
     */
    private String safeMeetingLink(Appointment appointment) {
        if (meetingAccessService.hasJoinableMeeting(appointment)) {
            return appointment.getMeetingLink().trim();
        }
        return "Link pending - will be shared shortly";
    }


    /*
     * ============================================================
     * SAFE VALUE
     * ============================================================
     *
     * WhatsApp template parameters cannot contain null/empty text.
     *
     * Since patient email is optional, we convert:
     *
     * null       -> "Not provided"
     * ""         -> "Not provided"
     * "   "      -> "Not provided"
     *
     * This prevents WhatsApp error 131008.
     */

    /**
     * Normalizes {@code null}/blank inputs to {@code "Not provided"} to prevent Meta
     * WhatsApp Cloud API error {@code 131008} (empty template parameter rejected).
     */
    private String safeValue(String value) {

        if (value == null || value.trim().isEmpty()) {
            return "Not provided";
        }

        return value.trim();
    }


    /*
     * ============================================================
     * SEND NORMAL WHATSAPP TEXT MESSAGE
     * ============================================================
     */

    private void sendMessage(String phone, String message) {

        try {

            if (phone == null || phone.isBlank()) {

                System.out.println(
                        "WhatsApp text message skipped: phone is missing."
                );

                return;
            }

            phone = formatPhone(phone);

            String url =
                    whatsappApiUrl
                            + "/"
                            + phoneNumberId
                            + "/messages";

            HttpHeaders headers = new HttpHeaders();

            headers.setContentType(
                    MediaType.APPLICATION_JSON
            );

            headers.setBearerAuth(accessToken);

            Map<String, Object> text =
                    new HashMap<>();

            text.put(
                    "body",
                    safeValue(message)
            );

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
                    "text"
            );

            body.put(
                    "text",
                    text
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
                    "WhatsApp Message Sent Successfully"
            );

            System.out.println(
                    "To      : " + phone
            );

            System.out.println(
                    "Status  : " + response.getStatusCode()
            );

            System.out.println(
                    "Response: " + response.getBody()
            );

            System.out.println(
                    "===================================="
            );

        } catch (Exception e) {

            System.err.println(
                    "===================================="
            );

            System.err.println(
                    "WhatsApp Message Failed"
            );

            System.err.println(
                    "To      : " + phone
            );

            System.err.println(
                    "Reason  : " + e.getMessage()
            );

            System.err.println(
                    "===================================="
            );
        }
    }


    /*
     * ============================================================
     * PRESCRIPTION TEMPLATE MESSAGE
     * ============================================================
     *
     * {{1}} = Patient name
     * {{2}} = Appointment ID
     * {{3}} = Prescription URL
     */

    private void sendPrescriptionTemplateMessage(
            String phone,
            String patientName,
            String appointmentId,
            String prescriptionUrl) {

        try {

            if (phone == null || phone.isBlank()) {

                System.out.println(
                        "Prescription WhatsApp skipped: phone is missing."
                );

                return;
            }

            phone = formatPhone(phone);

            String url =
                    whatsappApiUrl
                            + "/"
                            + phoneNumberId
                            + "/messages";

            HttpHeaders headers = new HttpHeaders();

            headers.setContentType(
                    MediaType.APPLICATION_JSON
            );

            headers.setBearerAuth(accessToken);


            /*
             * =====================================================
             * PARAMETER 1 - PATIENT NAME
             * =====================================================
             */

            Map<String, Object> patientParameter =
                    new HashMap<>();

            patientParameter.put(
                    "type",
                    "text"
            );

            patientParameter.put(
                    "text",
                    safeValue(patientName)
            );


            /*
             * =====================================================
             * PARAMETER 2 - APPOINTMENT ID
             * =====================================================
             */

            Map<String, Object> appointmentParameter =
                    new HashMap<>();

            appointmentParameter.put(
                    "type",
                    "text"
            );

            appointmentParameter.put(
                    "text",
                    safeValue(appointmentId)
            );


            /*
             * =====================================================
             * PARAMETER 3 - PRESCRIPTION URL
             * =====================================================
             */

            Map<String, Object> urlParameter =
                    new HashMap<>();

            urlParameter.put(
                    "type",
                    "text"
            );

            urlParameter.put(
                    "text",
                    safeValue(prescriptionUrl)
            );


            /*
             * =====================================================
             * BODY COMPONENT
             * =====================================================
             */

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
             * FINAL REQUEST BODY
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
                            + safeValue(patientName)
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
                            + safeValue(patientName)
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


    /*
     * ============================================================
     * GENERIC WHATSAPP TEMPLATE MESSAGE
     * ============================================================
     *
     * This method is used for:
     *
     * 1. Patient appointment confirmation
     * 2. Admin appointment notification
     * 3. Patient appointment reminder
     * 4. Admin appointment reminder
     *
     */

    /**
     * Sends an approved WhatsApp Business template message via Meta Graph API.
     * Used by patient/admin confirmations and reminders.
     */
    private void sendTemplateMessage(
            String phone,
            String templateName,
            List<String> parameters) {
        sendTemplateMessageChecked(phone, templateName, parameters);
    }

    /**
     * Sends an approved WhatsApp Business template message and returns actual delivery
     * status so callers never mark failed WhatsApp sends as delivered (GM-CR-04).
     *
     * @return {@code true} only when Meta Graph API accepted the request with 2xx
     */
    private boolean sendTemplateMessageChecked(
            String phone,
            String templateName,
            List<String> parameters) {

        try {
            if (phone == null || phone.isBlank()) {
                return false;
            }
            if (templateName == null || templateName.isBlank()) {
                return false;
            }
            if (parameters == null || parameters.isEmpty()) {
                return false;
            }

            phone = formatPhone(phone);

            List<Map<String, Object>> bodyParameters = new ArrayList<>();
            for (String parameter : parameters) {
                Map<String, Object> item = new HashMap<>();
                item.put("type", "text");
                item.put("text", safeValue(parameter));
                bodyParameters.add(item);
            }

            Map<String, Object> bodyComponent = new HashMap<>();
            bodyComponent.put("type", "body");
            bodyComponent.put("parameters", bodyParameters);

            Map<String, Object> template = new HashMap<>();
            template.put("name", templateName);
            template.put("language", Map.of("code", "en"));
            template.put("components", List.of(bodyComponent));

            Map<String, Object> body = new HashMap<>();
            body.put("messaging_product", "whatsapp");
            body.put("to", phone);
            body.put("type", "template");
            body.put("template", template);

            HttpHeaders headers = new HttpHeaders();
            headers.setContentType(MediaType.APPLICATION_JSON);
            headers.setBearerAuth(accessToken);

            String url = whatsappApiUrl + "/" + phoneNumberId + "/messages";
            ResponseEntity<String> response = restTemplate.postForEntity(
                    url,
                    new HttpEntity<>(body, headers),
                    String.class);

            return response != null && response.getStatusCode().is2xxSuccessful();
        } catch (Exception e) {
            System.err.println(
                    "WhatsApp template send failed (" + templateName + "): "
                            + e.getClass().getSimpleName());
            return false;
        }
    }

    /**
     * Dispatches patient and admin WhatsApp Meet-link notifications only when the
     * appointment has a verified {@code READY} Google Meet URL. Returns {@code true}
     * only when every attempted delivery succeeded (GM-CR-04).
     */
    public boolean sendMeetingLinkReadyTracked(Appointment appointment) {
        if (!meetingAccessService.hasJoinableMeeting(appointment)) {
            return false;
        }
        boolean patientOk = true;
        if (appointment.getPhone() != null && !appointment.getPhone().isBlank()) {
            List<String> patientParams = List.of(
                    safeValue(appointment.getFullName()),
                    safeValue(appointment.getAppointmentId()),
                    safeValue(appointment.getDoctorName()),
                    safeValue(appointment.getSpecialization()),
                    safeValue(String.valueOf(appointment.getAppointmentDate())),
                    safeValue(appointment.getSlot()),
                    safeMeetingLink(appointment));
            patientOk = sendTemplateMessageChecked(
                    appointment.getPhone(),
                    appointmentTemplateName,
                    patientParams);
        }

        List<String> adminParams = List.of(
                safeValue(appointment.getFullName()),
                safeValue(appointment.getPhone()),
                safeValue(appointment.getEmail()),
                safeValue(appointment.getDoctorName()),
                safeValue(String.valueOf(appointment.getAppointmentDate())),
                safeValue(appointment.getSlot()),
                safeValue(appointment.getAppointmentId()),
                safeMeetingLink(appointment));

        boolean admin1Ok = true;
        if (adminNumber1 != null && !adminNumber1.isBlank()) {
            admin1Ok = sendTemplateMessageChecked(adminNumber1, adminAppointmentTemplateName, adminParams);
        }
        boolean admin2Ok = true;
        if (adminNumber2 != null && !adminNumber2.isBlank()) {
            admin2Ok = sendTemplateMessageChecked(adminNumber2, adminAppointmentTemplateName, adminParams);
        }
        return patientOk && admin1Ok && admin2Ok;
    }

    /*
     * ============================================================
     * FORMAT PHONE NUMBER
     * ============================================================
     */

    /**
     * Strips formatting characters and prefixes {@code "91"} to 10-digit Indian numbers
     * so recipients match Meta Cloud API E.164 expectations (without leading {@code +}).
     */
    private String formatPhone(String phone) {

        if (phone == null) {
            return "";
        }

        phone = phone
                .replace("+", "")
                .replace(" ", "")
                .replace("-", "")
                .trim();


        /*
         * Already has India country code.
         */

        if (phone.startsWith("91") &&
                phone.length() == 12) {

            return phone;
        }


        /*
         * Indian 10 digit number.
         */

        if (phone.length() == 10) {

            return "91" + phone;
        }


        return phone;
    }


    /*
     * ============================================================
     * PATIENT APPOINTMENT CONFIRMATION
     * ============================================================
     *
     * Template parameters:
     *
     * {{1}} Patient name
     * {{2}} Appointment ID
     * {{3}} Doctor
     * {{4}} Specialization
     * {{5}} Date
     * {{6}} Time
     * {{7}} Meeting link
     */

    public void sendAppointmentConfirmation(
            Appointment appointment) {

        if (appointment == null) {

            System.out.println(
                    "WhatsApp appointment confirmation skipped: appointment is null."
            );

            return;
        }

        if (appointment.getPhone() == null ||
                appointment.getPhone().isBlank()) {

            System.out.println(
                    "WhatsApp appointment confirmation skipped: patient phone is missing."
            );

            return;
        }


        List<String> parameters =
                List.of(

                        safeValue(
                                appointment.getFullName()
                        ),

                        safeValue(
                                appointment.getAppointmentId()
                        ),

                        safeValue(
                                appointment.getDoctorName()
                        ),

                        safeValue(
                                appointment.getSpecialization()
                        ),

                        safeValue(
                                String.valueOf(
                                        appointment.getAppointmentDate()
                                )
                        ),

                        safeValue(
                                appointment.getSlot()
                        ),

                        safeMeetingLink(appointment)
                );


        sendTemplateMessage(

                appointment.getPhone(),

                appointmentTemplateName,

                parameters

        );
    }


    /*
     * ============================================================
     * ADMIN APPOINTMENT ALERT
     * ============================================================
     *
     * Template parameters:
     *
     * {{1}} Patient name
     * {{2}} Patient phone
     * {{3}} Patient email
     * {{4}} Doctor
     * {{5}} Date
     * {{6}} Time
     * {{7}} Appointment ID
     * {{8}} Meeting link
     *
     */

    public void sendAdminAppointmentAlert(
            Appointment appointment) {

        if (appointment == null) {

            System.out.println(
                    "Admin appointment WhatsApp skipped: appointment is null."
            );

            return;
        }


        /*
         * IMPORTANT:
         *
         * Email is optional.
         *
         * If email is empty/null, safeValue()
         * sends "Not provided" instead.
         */

        List<String> parameters =
                List.of(

                        safeValue(
                                appointment.getFullName()
                        ),

                        safeValue(
                                appointment.getPhone()
                        ),

                        safeValue(
                                appointment.getEmail()
                        ),

                        safeValue(
                                appointment.getDoctorName()
                        ),

                        safeValue(
                                String.valueOf(
                                        appointment.getAppointmentDate()
                                )
                        ),

                        safeValue(
                                appointment.getSlot()
                        ),

                        safeValue(
                                appointment.getAppointmentId()
                        ),

                        safeMeetingLink(appointment)
                );


        /*
         * =====================================================
         * ADMIN WHATSAPP #1
         * =====================================================
         */

        if (adminNumber1 != null &&
                !adminNumber1.isBlank()) {

            sendTemplateMessage(

                    adminNumber1,

                    adminAppointmentTemplateName,

                    parameters

            );

        } else {

            System.out.println(
                    "Admin WhatsApp #1 skipped: number is missing."
            );
        }


        /*
         * =====================================================
         * ADMIN WHATSAPP #2
         * =====================================================
         */

        if (adminNumber2 != null &&
                !adminNumber2.isBlank()) {

            sendTemplateMessage(

                    adminNumber2,

                    adminAppointmentTemplateName,

                    parameters

            );

        } else {

            System.out.println(
                    "Admin WhatsApp #2 skipped: number is missing."
            );
        }
    }


    /*
     * ============================================================
     * PRESCRIPTION READY
     * ============================================================
     */

    public void sendPrescriptionReady(Prescription prescription) {
        sendPrescriptionReady(prescription, null);
    }

    /**
     * Builds the scoped prescription view link using {@code FRONTEND_PUBLIC_URL} plus the
     * expiring {@code RX} capability token and sends the prescription-ready WhatsApp template.
     */
    public void sendPrescriptionReady(
            Prescription prescription,
            String accessToken) {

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
                    formatPhone(
                            prescription.getPatientPhone()
                    );


            String tokenQuery = (accessToken != null && !accessToken.isBlank())
                    ? "?token=" + java.net.URLEncoder.encode(accessToken, java.nio.charset.StandardCharsets.UTF_8)
                    : "";
            String prescriptionUrl =
                    safeValue(frontendPublicUrl)
                            + "/prescription/view/"
                            + safeValue(
                                    prescription.getAppointmentId()
                            )
                            + tokenQuery;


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
     *
     * Template parameters:
     *
     * {{1}} Patient name
     * {{2}} Appointment ID
     * {{3}} Doctor
     * {{4}} Specialization
     * {{5}} Date
     * {{6}} Time
     * {{7}} Meeting link
     *
     */

    public void sendAppointmentReminder(
            Appointment appointment) {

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


        List<String> parameters =
                List.of(

                        safeValue(
                                appointment.getFullName()
                        ),

                        safeValue(
                                appointment.getAppointmentId()
                        ),

                        safeValue(
                                appointment.getDoctorName()
                        ),

                        safeValue(
                                appointment.getSpecialization()
                        ),

                        safeValue(
                                String.valueOf(
                                        appointment.getAppointmentDate()
                                )
                        ),

                        safeValue(
                                appointment.getSlot()
                        ),

                        safeMeetingLink(appointment)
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
     *
     * Template parameters:
     *
     * {{1}} Patient name
     * {{2}} Patient phone
     * {{3}} Patient email
     * {{4}} Doctor
     * {{5}} Date
     * {{6}} Time
     * {{7}} Appointment ID
     * {{8}} Meeting link
     *
     */

    public void sendAdminAppointmentReminder(
            Appointment appointment) {

        if (appointment == null) {

            System.out.println(
                    "Admin WhatsApp reminder skipped: appointment is null."
            );

            return;
        }


        List<String> parameters =
                List.of(

                        safeValue(
                                appointment.getFullName()
                        ),

                        safeValue(
                                appointment.getPhone()
                        ),

                        safeValue(
                                appointment.getEmail()
                        ),

                        safeValue(
                                appointment.getDoctorName()
                        ),

                        safeValue(
                                String.valueOf(
                                        appointment.getAppointmentDate()
                                )
                        ),

                        safeValue(
                                appointment.getSlot()
                        ),

                        safeValue(
                                appointment.getAppointmentId()
                        ),

                        safeMeetingLink(appointment)
                );


        /*
         * =====================================================
         * ADMIN WHATSAPP #1
         * =====================================================
         */

        if (adminNumber1 != null &&
                !adminNumber1.isBlank()) {

            sendTemplateMessage(

                    adminNumber1,

                    adminReminderTemplateName,

                    parameters

            );
        }


        /*
         * =====================================================
         * ADMIN WHATSAPP #2
         * =====================================================
         */

        if (adminNumber2 != null &&
                !adminNumber2.isBlank()) {

            sendTemplateMessage(

                    adminNumber2,

                    adminReminderTemplateName,

                    parameters

            );
        }


        System.out.println(
                "Admin appointment reminder WhatsApp processed."
        );
    }

    /**
     * Non-blocking WhatsApp reassignment notice to the patient. Never throws or logs PII.
     */
    public boolean sendAppointmentReassignedPatient(Appointment appointment, String previousDoctorName) {
        if (appointment == null || appointment.getPhone() == null || appointment.getPhone().isBlank()) {
            return false;
        }
        String linkText = safeMeetingLink(appointment);
        String msg = "Karna Clinic: Your upcoming consultation (" + safeValue(appointment.getAppointmentId())
                + ") on " + safeValue(String.valueOf(appointment.getAppointmentDate()))
                + " at " + safeValue(appointment.getSlot())
                + " has been updated from " + safeValue(previousDoctorName)
                + " to " + safeValue(appointment.getDoctorName())
                + ". Your date, time, and payment remain unchanged. Meeting link: " + linkText;
        return sendTextMessageChecked(appointment.getPhone(), msg);
    }

    /** Non-blocking WhatsApp reassignment notice to the newly assigned doctor. */
    public boolean sendAppointmentReassignedDoctor(Appointment appointment, com.karnaclinic.entity.Doctor targetDoctor) {
        if (appointment == null || targetDoctor == null
                || targetDoctor.getPhone() == null || targetDoctor.getPhone().isBlank()) {
            return false;
        }
        String msg = "Karna Clinic: Upcoming consultation " + safeValue(appointment.getAppointmentId())
                + " on " + safeValue(String.valueOf(appointment.getAppointmentDate()))
                + " at " + safeValue(appointment.getSlot())
                + " has been reassigned to your schedule.";
        return sendTextMessageChecked(targetDoctor.getPhone(), msg);
    }

    private boolean sendTextMessageChecked(String rawPhone, String message) {
        if (rawPhone == null || rawPhone.isBlank()
                || whatsappApiUrl == null || whatsappApiUrl.isBlank()
                || phoneNumberId == null || phoneNumberId.isBlank()
                || accessToken == null || accessToken.isBlank()) {
            return false;
        }
        try {
            String phone = formatPhone(rawPhone);
            String url = whatsappApiUrl + "/" + phoneNumberId + "/messages";
            HttpHeaders headers = new HttpHeaders();
            headers.setContentType(MediaType.APPLICATION_JSON);
            headers.setBearerAuth(accessToken);

            Map<String, Object> text = new HashMap<>();
            text.put("body", safeValue(message));

            Map<String, Object> body = new HashMap<>();
            body.put("messaging_product", "whatsapp");
            body.put("to", phone);
            body.put("type", "text");
            body.put("text", text);

            ResponseEntity<String> response = restTemplate.postForEntity(
                    url,
                    new HttpEntity<>(body, headers),
                    String.class);
            return response.getStatusCode().is2xxSuccessful();
        } catch (Exception ex) {
            return false;
        }
    }

}