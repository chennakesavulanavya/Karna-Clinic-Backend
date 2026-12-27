package com.karnaclinic.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.when;

import java.lang.reflect.Field;
import java.net.SocketTimeoutException;

import org.junit.jupiter.api.Test;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestTemplate;

/**
 * Verifies P272R-MED-03: Brevo HTTP calls enforce explicit connect/read timeouts and
 * handle socket timeouts safely without throwing or exposing OTP values.
 */
class EmailServiceTimeoutTest {

    private static final String MEET_SECRET = "meet-secret-timeout-test-32-bytes-minimum!";

    @Test
    void createRestTemplateConfiguresExplicitConnectAndReadTimeouts() throws Exception {
        EmailService svc = new EmailService(new MeetingAccessService(MEET_SECRET));

        RestTemplate rt = svc.createRestTemplate();
        assertNotNull(rt);
        assertTrue(rt.getRequestFactory() instanceof SimpleClientHttpRequestFactory);

        SimpleClientHttpRequestFactory factory = (SimpleClientHttpRequestFactory) rt.getRequestFactory();
        Field connectField = SimpleClientHttpRequestFactory.class.getDeclaredField("connectTimeout");
        connectField.setAccessible(true);
        Field readField = SimpleClientHttpRequestFactory.class.getDeclaredField("readTimeout");
        readField.setAccessible(true);

        assertEquals(EmailService.BREVO_CONNECT_TIMEOUT_MS, connectField.getInt(factory));
        assertEquals(EmailService.BREVO_READ_TIMEOUT_MS, readField.getInt(factory));
    }

    @Test
    void sendPatientReportOtpEmailReturnsFalseOnTimeout() {
        EmailService spySvc = spy(new EmailService(new MeetingAccessService(MEET_SECRET)));
        ReflectionTestUtils.setField(spySvc, "brevoApiKey", "synthetic-test-key");

        RestTemplate timingOutRt = mock(RestTemplate.class);
        when(timingOutRt.postForEntity(anyString(), any(), eq(String.class)))
                .thenThrow(new ResourceAccessException("Read timed out", new SocketTimeoutException("read timeout")));
        doReturn(timingOutRt).when(spySvc).createRestTemplate();

        assertFalse(spySvc.sendPatientReportOtpEmail("bob@example.test", "Bob", "KC-P273", "492817"));
    }
}
