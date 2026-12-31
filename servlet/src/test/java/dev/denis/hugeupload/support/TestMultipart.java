package dev.denis.hugeupload.support;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.SequenceInputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.function.Supplier;

/**
 * Builds a {@code multipart/form-data} request body in the same wire shape browsers and
 * {@code curl -F} produce: metadata field first, then the file part, with the closing boundary.
 *
 * <p>Bodies can be materialised with {@link #bytes()} for small tests or streamed lazily with
 * {@link #stream()} for payloads that must not be held in memory.
 */
public final class TestMultipart {

    public static final String DEFAULT_BOUNDARY = "----HugeUploadTestBoundary7MA4YWxkTrZu0gW";

    private record Part(byte[] prefix, Supplier<InputStream> content, long contentLength) {
    }

    private final String boundary;
    private final List<Part> parts = new ArrayList<>();
    private boolean closingBoundary = true;

    public TestMultipart() {
        this(DEFAULT_BOUNDARY);
    }

    public TestMultipart(String boundary) {
        this.boundary = boundary;
    }

    public String boundary() {
        return boundary;
    }

    public String contentTypeHeader() {
        return "multipart/form-data; boundary=" + boundary;
    }

    /** A plain {@code metadata} form field (no part Content-Type), as browsers and curl send it. */
    public TestMultipart metadata(String json) {
        return metadata(json, null);
    }

    /** A {@code metadata} field with an explicit Content-Type (the tutorial shape). */
    public TestMultipart metadata(String json, String contentType) {
        byte[] content = json.getBytes(StandardCharsets.UTF_8);
        return addPart("metadata", null, contentType, () -> new ByteArrayInputStream(content), content.length);
    }

    public TestMultipart file(String filename, byte[] content) {
        return addPart("file", filename, "application/octet-stream",
                () -> new ByteArrayInputStream(content), content.length);
    }

    public TestMultipart file(String filename, long totalBytes, int chunkSize) {
        return addPart("file", filename, "application/octet-stream",
                () -> new TestContent.GeneratedInputStream(totalBytes, chunkSize), totalBytes);
    }

    public TestMultipart part(String name, String filename, String contentType, byte[] content) {
        return addPart(name, filename, contentType, () -> new ByteArrayInputStream(content), content.length);
    }

    /** Omits the closing {@code --boundary--} marker, producing a truncated multipart body. */
    public TestMultipart noClosingBoundary() {
        this.closingBoundary = false;
        return this;
    }

    private TestMultipart addPart(String name, String filename, String contentType,
                                  Supplier<InputStream> content, long contentLength) {
        StringBuilder header = new StringBuilder();
        header.append(parts.isEmpty() ? "--" : "\r\n--").append(boundary).append("\r\n");
        header.append("Content-Disposition: form-data; name=\"").append(name).append('"');
        if (filename != null) {
            header.append("; filename=\"").append(filename).append('"');
        }
        header.append("\r\n");
        if (contentType != null) {
            header.append("Content-Type: ").append(contentType).append("\r\n");
        }
        header.append("\r\n");
        parts.add(new Part(header.toString().getBytes(StandardCharsets.UTF_8), content, contentLength));
        return this;
    }

    private byte[] tail() {
        return ("\r\n--" + boundary + "--\r\n").getBytes(StandardCharsets.UTF_8);
    }

    /** Exact length of the wire body, for sending a Content-Length header. */
    public long length() {
        long length = 0;
        for (Part part : parts) {
            length += part.prefix().length + part.contentLength();
        }
        if (closingBoundary) {
            length += tail().length;
        }
        return length;
    }

    /** A fresh stream of the complete body; content parts are generated lazily. */
    public InputStream stream() {
        List<InputStream> streams = new ArrayList<>();
        for (Part part : parts) {
            streams.add(new ByteArrayInputStream(part.prefix()));
            streams.add(part.content().get());
        }
        if (closingBoundary) {
            streams.add(new ByteArrayInputStream(tail()));
        }
        return new SequenceInputStream(Collections.enumeration(streams));
    }

    /** The complete body as a byte array. Use only for bodies that fit comfortably in test memory. */
    public byte[] bytes() {
        try (InputStream in = stream()) {
            return in.readAllBytes();
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }
}
