package com.karnaclinic.security;

import java.io.BufferedReader;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.Set;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ReadListener;
import jakarta.servlet.ServletException;
import jakarta.servlet.ServletInputStream;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletRequestWrapper;
import jakarta.servlet.http.HttpServletResponse;

/**
 * Enforces the 1 MB hard request-body size limit on unauthenticated webhook endpoints
 * <b>before</b> Spring MVC binds {@code @RequestBody byte[]} into JVM heap memory
 * (P26BR-MED-02).
 *
 * <p><b>Why this is required beyond controller checks and {@code max-swallow-size}:</b>
 * Checking {@code rawBody.length} inside a controller happens only after Tomcat/Spring
 * has already buffered the entire payload into memory. {@code server.tomcat.max-swallow-size}
 * only caps unread bytes discarded after aborting a request. This filter checks
 * {@code Content-Length} immediately, streams chunked/unknown-length bodies into a bounded
 * buffer stopping at {@code MAX_WEBHOOK_BODY_BYTES + 1} bytes, returns HTTP {@code 413}
 * without further reads, and replays the exact unmodified raw bytes to the controller so
 * HMAC-SHA256 verification remains byte-exact.</p>
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE)
public class WebhookBodySizeLimitFilter extends OncePerRequestFilter {

    public static final int MAX_WEBHOOK_BODY_BYTES = 1_048_576; // 1 MB
    private static final int READ_BUFFER_BYTES = 8_192;
    private static final Logger log = LoggerFactory.getLogger(WebhookBodySizeLimitFilter.class);
    private static final Set<String> WEBHOOK_PATHS = Set.of(
            "/api/payment/webhook",
            "/api/whatsapp/webhook");

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        if (!"POST".equalsIgnoreCase(request.getMethod())) {
            return true;
        }
        String uri = request.getRequestURI();
        String contextPath = request.getContextPath();
        if (contextPath != null && !contextPath.isEmpty() && uri.startsWith(contextPath)) {
            uri = uri.substring(contextPath.length());
        }
        return !WEBHOOK_PATHS.contains(uri);
    }

    @Override
    protected void doFilterInternal(
            HttpServletRequest request,
            HttpServletResponse response,
            FilterChain filterChain) throws ServletException, IOException {

        long contentLength = request.getContentLengthLong();
        if (contentLength > MAX_WEBHOOK_BODY_BYTES) {
            log.warn("Webhook request rejected before buffering: Content-Length exceeds limit.");
            writePayloadTooLarge(response);
            return;
        }

        byte[] boundedBody = readBoundedBytes(request.getInputStream());
        if (boundedBody == null) {
            log.warn("Webhook request rejected during bounded read: body exceeds limit.");
            writePayloadTooLarge(response);
            return;
        }

        filterChain.doFilter(new CachedRawBodyRequestWrapper(request, boundedBody), response);
    }

    /**
     * Reads at most {@code MAX_WEBHOOK_BODY_BYTES + 1} bytes from {@code inputStream}.
     * Returns {@code null} immediately once the limit is exceeded so oversized chunked
     * requests never allocate unbounded heap memory.
     */
    private byte[] readBoundedBytes(InputStream inputStream) throws IOException {
        if (inputStream == null) {
            return new byte[0];
        }
        ByteArrayOutputStream buffer = new ByteArrayOutputStream(READ_BUFFER_BYTES);
        byte[] chunk = new byte[READ_BUFFER_BYTES];
        int totalRead = 0;

        while (true) {
            int remainingAllowedPlusOne = (MAX_WEBHOOK_BODY_BYTES + 1) - totalRead;
            int toRead = Math.min(chunk.length, remainingAllowedPlusOne);
            int read = inputStream.read(chunk, 0, toRead);
            if (read == -1) {
                break;
            }
            totalRead += read;
            if (totalRead > MAX_WEBHOOK_BODY_BYTES) {
                return null;
            }
            buffer.write(chunk, 0, read);
        }
        return buffer.toByteArray();
    }

    private void writePayloadTooLarge(HttpServletResponse response) throws IOException {
        response.setStatus(HttpStatus.PAYLOAD_TOO_LARGE.value());
        response.setContentType(MediaType.TEXT_PLAIN_VALUE);
        response.setCharacterEncoding(StandardCharsets.UTF_8.name());
        response.getWriter().write("Webhook payload exceeds limit");
        response.getWriter().flush();
    }

    /** Replays the exact raw bytes read by the filter so HMAC-SHA256 matches wire data. */
    private static final class CachedRawBodyRequestWrapper extends HttpServletRequestWrapper {

        private final byte[] rawBody;

        private CachedRawBodyRequestWrapper(HttpServletRequest request, byte[] rawBody) {
            super(request);
            this.rawBody = rawBody;
        }

        @Override
        public int getContentLength() {
            return rawBody.length;
        }

        @Override
        public long getContentLengthLong() {
            return rawBody.length;
        }

        @Override
        public ServletInputStream getInputStream() {
            ByteArrayInputStream bais = new ByteArrayInputStream(rawBody);
            return new ServletInputStream() {
                @Override
                public boolean isFinished() {
                    return bais.available() == 0;
                }

                @Override
                public boolean isReady() {
                    return true;
                }

                @Override
                public void setReadListener(ReadListener readListener) {
                    // Synchronous servlet processing only.
                }

                @Override
                public int read() {
                    return bais.read();
                }

                @Override
                public int read(byte[] b, int off, int len) {
                    return bais.read(b, off, len);
                }
            };
        }

        @Override
        public BufferedReader getReader() {
            String encoding = getCharacterEncoding();
            String charset = (encoding != null && !encoding.isBlank())
                    ? encoding
                    : StandardCharsets.UTF_8.name();
            try {
                return new BufferedReader(new InputStreamReader(getInputStream(), charset));
            } catch (IOException ex) {
                return new BufferedReader(new InputStreamReader(getInputStream(), StandardCharsets.UTF_8));
            }
        }
    }
}
