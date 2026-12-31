package dev.denis.hugeupload.api;

import dev.denis.hugeupload.error.InvalidUploadException;
import dev.denis.hugeupload.error.StorageException;
import dev.denis.hugeupload.error.UploadTimedOutException;
import dev.denis.hugeupload.error.UploadTooLargeException;
import dev.denis.hugeupload.service.StreamingUploadService;
import dev.denis.hugeupload.service.UploadConcurrencyGate;
import jakarta.servlet.http.HttpServlet;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;

/**
 * The endpoint this whole project is about: {@code POST /api/upload}.
 *
 * <p>This is a plain {@link HttpServlet}, mapped to the exact path {@code /api/upload} by
 * {@code UploadServletConfig}. It does not go through {@code DispatcherServlet}, so Spring's
 * multipart resolver never parses — and never spools — the request. The raw body arrives through
 * {@link HttpServletRequest#getInputStream()} and is consumed incrementally by
 * {@link StreamingUploadService}.
 *
 * <p>Why not a Spring MVC controller that simply avoids {@code MultipartFile}? Because the
 * multipart parse is triggered by the request's content type inside {@code DispatcherServlet}, not
 * by the handler's parameter types: by the time the controller method runs, the container has
 * already read the whole body into memory or a temp file and the request's input stream is
 * exhausted. This servlet is the scoped bypass: the rest of the application keeps normal Spring MVC
 * multipart support for every other path.
 *
 * <p>One Tomcat worker thread is occupied for the full duration of each transfer. The
 * {@link UploadConcurrencyGate} bounds how many transfers may be in flight and rejects the rest
 * with 503 and {@code Retry-After} before reading a byte — see the README for the policy and the
 * Tomcat thread-pool settings around it.
 */
public class StreamingUploadServlet extends HttpServlet {

    private static final Logger log = LoggerFactory.getLogger(StreamingUploadServlet.class);

    private static final String RETRY_AFTER_SECONDS = "5";

    private final StreamingUploadService uploads;
    private final UploadConcurrencyGate gate;
    private final ProblemDetailsWriter problems;
    private final JsonMapper jsonMapper;

    public StreamingUploadServlet(StreamingUploadService uploads,
                                  UploadConcurrencyGate gate,
                                  ProblemDetailsWriter problems,
                                  JsonMapper jsonMapper) {
        this.uploads = uploads;
        this.gate = gate;
        this.problems = problems;
        this.jsonMapper = jsonMapper;
    }

    @Override
    protected void service(HttpServletRequest request, HttpServletResponse response) throws IOException {
        if (!"POST".equalsIgnoreCase(request.getMethod())) {
            response.setHeader(HttpHeaders.ALLOW, "POST");
            problems.write(response, HttpStatus.METHOD_NOT_ALLOWED, "Method not allowed",
                    "Uploads are accepted with POST only");
            return;
        }
        handleUpload(request, response);
    }

    private void handleUpload(HttpServletRequest request, HttpServletResponse response) throws IOException {
        // Cheap checks first: no body bytes are read until the content type is known to be
        // something we can parse and a free upload slot exists.
        MediaType mediaType;
        try {
            mediaType = MediaType.parseMediaType(request.getContentType());
        } catch (IllegalArgumentException e) {
            problems.write(response, HttpStatus.UNSUPPORTED_MEDIA_TYPE, "Unsupported media type",
                    "Expected a multipart/form-data request with a boundary parameter");
            return;
        }
        if (!"multipart".equalsIgnoreCase(mediaType.getType())
                || !"form-data".equalsIgnoreCase(mediaType.getSubtype())) {
            problems.write(response, HttpStatus.UNSUPPORTED_MEDIA_TYPE, "Unsupported media type",
                    "Expected a multipart/form-data request with a boundary parameter");
            return;
        }
        String boundary = mediaType.getParameter("boundary");
        if (boundary != null && boundary.length() >= 2
                && boundary.startsWith("\"") && boundary.endsWith("\"")) {
            boundary = boundary.substring(1, boundary.length() - 1);
        }
        if (boundary == null || boundary.isBlank()) {
            problems.write(response, HttpStatus.BAD_REQUEST, "Invalid upload request",
                    "multipart/form-data request is missing a boundary parameter");
            return;
        }

        if (!gate.tryAcquire()) {
            // Rejected without reading the body: queueing a multi-gigabyte upload behind other
            // uploads only makes the caller wait and time out. Fail fast with a Retry-After.
            response.setHeader(HttpHeaders.RETRY_AFTER, RETRY_AFTER_SECONDS);
            problems.write(response, HttpStatus.SERVICE_UNAVAILABLE, "Too many uploads in progress",
                    "All " + gate.maxConcurrentUploads() + " upload slots are busy; retry shortly");
            return;
        }

        long startedAt = System.nanoTime();
        try {
            UploadResult result;
            try (InputStream body = request.getInputStream()) {
                result = uploads.store(body, boundary, startedAt);
            }
            writeResult(response, result);
        } catch (UploadTooLargeException ex) {
            problems.write(response, HttpStatus.CONTENT_TOO_LARGE, "Upload too large", ex.getMessage());
        } catch (UploadTimedOutException ex) {
            problems.write(response, HttpStatus.REQUEST_TIMEOUT, "Upload timed out", ex.getMessage());
        } catch (InvalidUploadException ex) {
            problems.write(response, HttpStatus.BAD_REQUEST, "Invalid upload request", ex.getMessage());
        } catch (StorageException ex) {
            // The exception message names server-side paths; log it, do not echo it to the caller.
            log.error("Storage failure", ex);
            problems.write(response, HttpStatus.INTERNAL_SERVER_ERROR, "Storage failure",
                    "The upload could not be stored; the server logged the details");
        } catch (IOException ex) {
            // The client went away mid-upload (or sent fewer bytes than it promised). The storage
            // backend has already deleted the partial file; there is usually nobody left to read a
            // response, so a failed write here is ignored.
            log.debug("Upload aborted before completion: {}", ex.toString());
            writeProblemQuietly(response, HttpStatus.BAD_REQUEST, "Invalid upload request",
                    "The upload body ended before the multipart request was complete");
        } catch (RuntimeException ex) {
            log.error("Unexpected upload failure", ex);
            problems.write(response, HttpStatus.INTERNAL_SERVER_ERROR, "Upload failed",
                    "Unexpected server error while storing the upload");
        } finally {
            gate.release();
        }
    }

    private void writeResult(HttpServletResponse response, UploadResult result) throws IOException {
        byte[] body = jsonMapper.writeValueAsBytes(result);
        response.setStatus(HttpServletResponse.SC_CREATED);
        response.setContentType(MediaType.APPLICATION_JSON_VALUE);
        response.setCharacterEncoding(StandardCharsets.UTF_8.name());
        response.setContentLength(body.length);
        response.getOutputStream().write(body);
    }

    private void writeProblemQuietly(HttpServletResponse response, HttpStatus status,
                                     String title, String detail) {
        if (response.isCommitted()) {
            return;
        }
        try {
            problems.write(response, status, title, detail);
        } catch (IOException ignored) {
            // The client is gone; nothing to report to.
        }
    }
}
