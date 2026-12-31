package dev.denis.hugeupload.config;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;
import org.springframework.util.unit.DataSize;

import java.time.Duration;

/**
 * Application-level upload policy and thread-budget knobs for the servlet stack.
 *
 * <p><strong>These are the only upload limits that apply to {@code POST /api/upload}.</strong>
 * Spring's {@code spring.servlet.multipart.*} settings (including Boot's 1MB default
 * {@code max-file-size}) and Tomcat's multipart-part limits only govern requests parsed by the
 * servlet container as multipart — which our upload is deliberately not. See
 * {@link UploadServletConfig} for how the upload path is routed around {@code DispatcherServlet}.
 *
 * <p>Besides the per-part limits below, the whole request body (preamble, part headers, metadata and
 * file) is capped at {@code max-bytes + max-metadata-bytes + 64KB} and the request may contain at
 * most {@code max-parts} parts. Requests with an unexpected part are rejected rather than drained.
 *
 * @param storageRoot          directory uploaded bytes are written to
 * @param maxBytes             largest file part we accept, enforced while the bytes arrive
 * @param maxMetadataBytes     largest {@code metadata} part we accept
 * @param readBufferSize       size of the fixed chunk read from the request and written to disk
 *                             (positive, max 16MB); memory per in-flight upload is bounded by it
 * @param maxConcurrentUploads maximum simultaneous uploads before new ones are rejected with 503;
 *                             each in-flight upload holds one Tomcat worker thread for its duration
 * @param maxParts             maximum multipart parts in a request (metadata + file is two)
 * @param maxDuration          wall-clock deadline for a whole upload, checked between reads; a
 *                             stalled connection is ended sooner by {@code readStallTimeout}
 * @param readStallTimeout     Tomcat read timeout while a request body is being uploaded: how long a
 *                             read may wait for more bytes before the transfer is aborted
 * @param legacyEndpointsEnabled whether to expose the demonstration anti-pattern endpoints
 */
@ConfigurationProperties("upload")
public record UploadProperties(
        @DefaultValue("${java.io.tmpdir}/huge-upload/servlet-storage") String storageRoot,
        @DefaultValue("5GB") DataSize maxBytes,
        @DefaultValue("64KB") DataSize maxMetadataBytes,
        @DefaultValue("64KB") DataSize readBufferSize,
        @DefaultValue("8") int maxConcurrentUploads,
        @DefaultValue("8") int maxParts,
        @DefaultValue("2h") Duration maxDuration,
        @DefaultValue("30s") Duration readStallTimeout,
        @DefaultValue("true") boolean legacyEndpointsEnabled) {

    /** A read buffer is held per in-flight upload; beyond this it is not a sane tuning value. */
    public static final long MAX_READ_BUFFER_SIZE_BYTES = 16L * 1024 * 1024;

    public UploadProperties {
        if (storageRoot == null || storageRoot.isBlank()) {
            throw new IllegalArgumentException("upload.storage-root must not be blank");
        }
        requirePositive("upload.max-bytes", maxBytes);
        requirePositive("upload.max-metadata-bytes", maxMetadataBytes);
        requirePositive("upload.read-buffer-size", readBufferSize);
        long bufferBytes = readBufferSize.toBytes();
        if (bufferBytes > MAX_READ_BUFFER_SIZE_BYTES) {
            throw new IllegalArgumentException("upload.read-buffer-size must not exceed 16MB / "
                    + MAX_READ_BUFFER_SIZE_BYTES + " bytes (got " + bufferBytes + " bytes)");
        }
        if (maxConcurrentUploads < 1) {
            throw new IllegalArgumentException(
                    "upload.max-concurrent-uploads must be at least 1 (got " + maxConcurrentUploads + ")");
        }
        if (maxParts < 1) {
            throw new IllegalArgumentException(
                    "upload.max-parts must be at least 1 (got " + maxParts + ")");
        }
        requirePositive("upload.max-duration", maxDuration);
        requirePositive("upload.read-stall-timeout", readStallTimeout);
        long stallMillis;
        try {
            stallMillis = readStallTimeout.toMillis();
        } catch (ArithmeticException e) {
            throw new IllegalArgumentException("upload.read-stall-timeout is too large", e);
        }
        if (stallMillis < 1 || stallMillis > Integer.MAX_VALUE) {
            throw new IllegalArgumentException("upload.read-stall-timeout must be between 1ms and "
                    + Integer.MAX_VALUE + "ms (got " + stallMillis + "ms)");
        }
    }

    private static void requirePositive(String name, DataSize value) {
        if (value == null) {
            throw new IllegalArgumentException(name + " must be configured");
        }
        if (value.toBytes() <= 0) {
            throw new IllegalArgumentException(
                    name + " must be positive (got " + value.toBytes() + " bytes)");
        }
    }

    private static void requirePositive(String name, Duration value) {
        if (value == null) {
            throw new IllegalArgumentException(name + " must be configured");
        }
        if (value.isZero() || value.isNegative()) {
            throw new IllegalArgumentException(name + " must be positive (got " + value + ")");
        }
    }
}
