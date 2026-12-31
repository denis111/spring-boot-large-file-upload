package dev.denis.hugeupload.service;

import dev.denis.hugeupload.api.UploadMetadata;
import dev.denis.hugeupload.api.UploadResult;
import dev.denis.hugeupload.config.UploadProperties;
import dev.denis.hugeupload.error.InvalidUploadException;
import dev.denis.hugeupload.error.UploadTimedOutException;
import dev.denis.hugeupload.error.UploadTooLargeException;
import dev.denis.hugeupload.storage.StorageBackend;
import dev.denis.hugeupload.storage.StorageSpec;
import dev.denis.hugeupload.storage.StoredUpload;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.UUID;

import static dev.denis.hugeupload.util.Filenames.sanitize;

/**
 * Consumes the raw multipart request body and hands the file part to storage.
 *
 * <p>This is the servlet-stack counterpart of the WebFlux module's {@code PartEventUploadService}:
 * parts are handled strictly in order, one at a time, so nothing piles up in memory. The difference
 * is that the stream is a blocking {@link InputStream}: there is no demand signal to propagate, and
 * a full read buffer means we wait for the network or the disk on the calling thread.
 *
 * <p>Consequences that shape the code:
 * <ul>
 *   <li>Parts are processed in a single pass, so {@code metadata} must be sent <em>before</em>
 *       {@code file} — there is no second pass to look it up.</li>
 *   <li>Only {@code metadata} and {@code file} are accepted; any other part is rejected before its
 *       body is read, and the number of parts is capped by {@code upload.max-parts}.</li>
 *   <li>The metadata part is bounded separately ({@code upload.max-metadata-bytes}); the file part's
 *       ceiling is enforced inside the storage backend as the bytes flow past. In addition, every
 *       byte read from the request (preamble, headers, metadata and file) counts against a total
 *       request ceiling, and every read checks the wall-clock upload deadline — so no request can
 *       hold a worker thread and an upload slot by sending data that is never stored.</li>
 * </ul>
 */
@Service
public class StreamingUploadService {

    private static final Logger log = LoggerFactory.getLogger(StreamingUploadService.class);

    public static final String METADATA_PART = "metadata";
    public static final String FILE_PART = "file";

    /**
     * Allowance on top of {@code max-bytes + max-metadata-bytes} for multipart framing: boundary
     * markers and the part headers themselves (which the parser caps at 16KB per part).
     */
    private static final long FRAMING_ALLOWANCE_BYTES = 64L * 1024;

    private final StorageBackend storage;
    private final UploadMetadataCodec metadataCodec;
    private final int maxMetadataBytes;
    private final int readBufferSize;
    private final int maxParts;
    private final long maxRequestBytes;
    private final long maxDurationMillis;
    private final long maxDurationNanos;

    public StreamingUploadService(StorageBackend storage,
                                  UploadMetadataCodec metadataCodec,
                                  UploadProperties properties) {
        this.storage = storage;
        this.metadataCodec = metadataCodec;
        this.maxMetadataBytes = Math.toIntExact(
                Math.min(properties.maxMetadataBytes().toBytes(), Integer.MAX_VALUE));
        this.readBufferSize = Math.toIntExact(properties.readBufferSize().toBytes());
        this.maxParts = properties.maxParts();
        this.maxRequestBytes = saturatingAdd(
                saturatingAdd(properties.maxBytes().toBytes(), properties.maxMetadataBytes().toBytes()),
                FRAMING_ALLOWANCE_BYTES);
        Duration maxDuration = properties.maxDuration();
        this.maxDurationMillis = toMillisSaturated(maxDuration);
        this.maxDurationNanos = toNanosSaturated(maxDuration);
    }

    /**
     * Parses {@code body} as multipart/form-data with the given boundary, stores the file part and
     * returns what was stored.
     *
     * @throws IOException if the request body cannot be read (typically: the client went away)
     */
    public UploadResult store(InputStream body, String boundary, long startedAt) throws IOException {
        InputStream metered = new MeteredInputStream(body, startedAt, maxRequestBytes,
                maxDurationMillis, maxDurationNanos);
        MultipartParser parser = new MultipartParser(metered, boundary, readBufferSize);
        UploadMetadata metadata = null;
        StorageSpec spec = null;
        StoredUpload stored = null;
        try {
            int parts = 0;
            while (parser.nextPart()) {
                if (++parts > maxParts) {
                    throw new InvalidUploadException(
                            "Multipart request contains more than " + maxParts + " parts");
                }
                String partName = parser.name();
                switch (partName) {
                    case METADATA_PART -> metadata = readMetadata(parser);
                    case FILE_PART -> {
                        metadata = requireMetadataBeforeFile(metadata);
                        if (stored != null) {
                            throw new InvalidUploadException(
                                    "Only one '" + FILE_PART + "' part is supported");
                        }
                        // The metadata document is authoritative for the filename: it is the field
                        // the application defined and validated. The multipart filename is transport
                        // trivia that clients mangle, omit, or send as a full path, so it is only
                        // ever logged — sanitized, like every other client-supplied string.
                        String declared = metadata.filename();
                        String safeDeclared = sanitize(declared);
                        if (parser.filename() != null && !parser.filename().equals(declared)) {
                            log.debug("Multipart filename '{}' differs from metadata filename '{}'; "
                                    + "using the metadata value", sanitize(parser.filename()), safeDeclared);
                        }
                        spec = new StorageSpec(UUID.randomUUID().toString(), safeDeclared,
                                metadata.contentType());
                        stored = storage.store(parser.body(), spec);
                    }
                    default -> throw new InvalidUploadException(
                            "Unexpected multipart part '" + sanitize(partName) + "'");
                }
            }
            if (stored == null || spec == null) {
                throw new InvalidUploadException(
                        "No multipart part named '" + FILE_PART + "' was found in the request");
            }
            return toResult(stored, spec, startedAt);
        } catch (IOException | RuntimeException e) {
            // The file was already committed, but a later part made the request invalid or the
            // connection died before the closing boundary. Do not leave a stored object behind for
            // a request that did not complete.
            if (stored != null) {
                rollback(stored.key(), e);
            }
            throw e;
        }
    }

    private UploadMetadata readMetadata(MultipartParser parser) throws IOException {
        InputStream content = parser.body();
        ByteArrayOutputStream collected = new ByteArrayOutputStream();
        byte[] buffer = new byte[Math.min(readBufferSize, 8192)];
        int read;
        while ((read = content.read(buffer)) != -1) {
            if (collected.size() + (long) read > maxMetadataBytes) {
                throw new UploadTooLargeException("Part '" + METADATA_PART
                        + "' exceeds the configured limit of " + maxMetadataBytes + " bytes");
            }
            collected.write(buffer, 0, read);
        }
        return metadataCodec.decode(collected.toString(StandardCharsets.UTF_8));
    }

    private static UploadMetadata requireMetadataBeforeFile(UploadMetadata metadata) {
        if (metadata == null) {
            // Streaming means one pass: we cannot rewind to look up a part that has not arrived yet.
            throw new InvalidUploadException(
                    "Part '" + METADATA_PART + "' must be sent before part '" + FILE_PART + "'");
        }
        return metadata;
    }

    private void rollback(String key, Exception cause) {
        try {
            storage.delete(key);
            log.warn("Removed stored upload {} after the request failed later: {}", key, cause.getMessage());
        } catch (RuntimeException deleteFailure) {
            log.warn("Could not remove stored upload {} after the request failed", key, deleteFailure);
        }
    }

    private UploadResult toResult(StoredUpload stored, StorageSpec spec, long startedAt) {
        long elapsedMillis = (System.nanoTime() - startedAt) / 1_000_000;
        log.info("Upload complete: {} bytes in {} ms", stored.size(), elapsedMillis);
        return new UploadResult(stored.key(), spec.filename(), stored.size(), stored.sha256(),
                elapsedMillis);
    }

    private static long saturatingAdd(long left, long right) {
        long sum = left + right;
        return sum < 0 ? Long.MAX_VALUE : sum;
    }

    private static long toMillisSaturated(Duration duration) {
        try {
            return duration.toMillis();
        } catch (ArithmeticException e) {
            return Long.MAX_VALUE;
        }
    }

    private static long toNanosSaturated(Duration duration) {
        try {
            return duration.toNanos();
        } catch (ArithmeticException e) {
            return Long.MAX_VALUE;
        }
    }

    /**
     * Enforces the two request-wide bounds that do not belong to a single part: the total number of
     * body bytes read (framing, preamble, metadata and file together) and the wall-clock deadline.
     * The deadline is checked on every read; a connection that stops sending altogether is ended by
     * Tomcat's upload stall timeout, because a blocked read cannot be interrupted from here.
     */
    private static final class MeteredInputStream extends InputStream {

        private final InputStream delegate;
        private final long startedAt;
        private final long maxRequestBytes;
        private final long maxDurationMillis;
        private final long maxDurationNanos;
        private long totalBytes;

        private MeteredInputStream(InputStream delegate, long startedAt, long maxRequestBytes,
                                   long maxDurationMillis, long maxDurationNanos) {
            this.delegate = delegate;
            this.startedAt = startedAt;
            this.maxRequestBytes = maxRequestBytes;
            this.maxDurationMillis = maxDurationMillis;
            this.maxDurationNanos = maxDurationNanos;
        }

        @Override
        public int read() throws IOException {
            byte[] one = new byte[1];
            int read = read(one, 0, 1);
            return read < 0 ? -1 : (one[0] & 0xFF);
        }

        @Override
        public int read(byte[] b, int off, int len) throws IOException {
            checkDeadline();
            int read = delegate.read(b, off, len);
            if (read > 0) {
                totalBytes += read;
                if (totalBytes > maxRequestBytes) {
                    throw new UploadTooLargeException("Request body exceeds the configured ceiling of "
                            + maxRequestBytes + " bytes (read " + totalBytes + " bytes)");
                }
                checkDeadline();
            } else if (read < 0) {
                checkDeadline();
            }
            return read;
        }

        private void checkDeadline() {
            if (System.nanoTime() - startedAt > maxDurationNanos) {
                throw new UploadTimedOutException(
                        "Upload exceeded the configured duration of " + maxDurationMillis + " ms");
            }
        }
    }
}
