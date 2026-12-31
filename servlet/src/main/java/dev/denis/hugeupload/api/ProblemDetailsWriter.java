package dev.denis.hugeupload.api;

import jakarta.servlet.http.HttpServletResponse;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ProblemDetail;
import org.springframework.stereotype.Component;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.nio.charset.StandardCharsets;

/**
 * Writes RFC 9457 problem details from the streaming servlet.
 *
 * <p>The {@code @RestControllerAdvice} that maps exceptions for Spring MVC controllers never sees
 * this endpoint's failures: the request is handled by a plain servlet outside
 * {@code DispatcherServlet}. So the error response is written here, in the same shape the WebFlux
 * module produces.
 */
@Component
public class ProblemDetailsWriter {

    private final JsonMapper jsonMapper;

    public ProblemDetailsWriter(JsonMapper jsonMapper) {
        this.jsonMapper = jsonMapper;
    }

    public void write(HttpServletResponse response, HttpStatus status, String title, String detail)
            throws IOException {
        ProblemDetail problem = ProblemDetail.forStatusAndDetail(status, detail);
        problem.setTitle(title);
        byte[] body = jsonMapper.writeValueAsBytes(problem);
        response.setStatus(status.value());
        response.setContentType(MediaType.APPLICATION_PROBLEM_JSON_VALUE);
        response.setCharacterEncoding(StandardCharsets.UTF_8.name());
        response.setContentLength(body.length);
        // We stop reading the request body at the first error. Closing the connection keeps the
        // unread remainder from being swallowed at length or mistaken for the next request on a
        // keep-alive connection.
        response.setHeader(HttpHeaders.CONNECTION, "close");
        response.getOutputStream().write(body);
    }
}
