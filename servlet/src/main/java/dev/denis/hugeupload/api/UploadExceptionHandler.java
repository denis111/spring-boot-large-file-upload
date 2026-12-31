package dev.denis.hugeupload.api;

import dev.denis.hugeupload.error.InvalidUploadException;
import dev.denis.hugeupload.error.StorageException;
import dev.denis.hugeupload.error.UploadTimedOutException;
import dev.denis.hugeupload.error.UploadTooLargeException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

/**
 * Maps upload failures raised by the Spring MVC controllers (the legacy demonstrations) onto status
 * codes a client can act on.
 *
 * <p>The streaming endpoint is not a Spring MVC handler and never reaches this advice; it writes its
 * own problem details in {@link ProblemDetailsWriter} because {@code DispatcherServlet} is not
 * involved at all.
 */
@RestControllerAdvice
public class UploadExceptionHandler {

    private static final Logger log = LoggerFactory.getLogger(UploadExceptionHandler.class);

    @ExceptionHandler(UploadTooLargeException.class)
    public ResponseEntity<ProblemDetail> onTooLarge(UploadTooLargeException ex) {
        return problem(HttpStatus.CONTENT_TOO_LARGE, "Upload too large", ex.getMessage());
    }

    @ExceptionHandler(UploadTimedOutException.class)
    public ResponseEntity<ProblemDetail> onTimedOut(UploadTimedOutException ex) {
        return problem(HttpStatus.REQUEST_TIMEOUT, "Upload timed out", ex.getMessage());
    }

    @ExceptionHandler(InvalidUploadException.class)
    public ResponseEntity<ProblemDetail> onInvalid(InvalidUploadException ex) {
        return problem(HttpStatus.BAD_REQUEST, "Invalid upload request", ex.getMessage());
    }

    @ExceptionHandler(StorageException.class)
    public ResponseEntity<ProblemDetail> onStorageFailure(StorageException ex) {
        // Keep path-bearing details out of the response; they are logged server-side.
        log.error("Storage failure", ex);
        return problem(HttpStatus.INTERNAL_SERVER_ERROR, "Storage failure",
                "The upload could not be stored; the server logged the details");
    }

    private static ResponseEntity<ProblemDetail> problem(HttpStatus status, String title, String detail) {
        ProblemDetail body = ProblemDetail.forStatusAndDetail(status, detail);
        body.setTitle(title);
        return ResponseEntity.status(status).body(body);
    }
}
