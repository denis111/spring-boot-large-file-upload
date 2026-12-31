package dev.denis.hugeupload.service;

import dev.denis.hugeupload.error.InvalidUploadException;
import org.springframework.http.ContentDisposition;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.Objects;

/**
 * A small incremental {@code multipart/form-data} reader for the raw servlet request stream.
 *
 * <p>Spring's multipart resolver is deliberately kept away from this endpoint (see
 * {@code UploadServletConfig}), so the framing has to be parsed here — and parsed <em>as the bytes
 * arrive</em>, never by buffering the request. The parser reads the request into one fixed-size
 * buffer and exposes each part's body as an {@link InputStream} that ends at the next boundary
 * marker. A file part can therefore be streamed straight to storage: memory is bounded by the
 * buffer size regardless of the part's size.
 *
 * <p>The subtle part is that a boundary marker can straddle two reads. The body scanner keeps the
 * last {@code delimiter.length - 1} bytes of every refill uncommitted until it has seen enough
 * following bytes to know whether they are the start of a marker or just file content. That is why
 * the buffer always has room for the hold-back plus one full read.
 *
 * <p>Scope: this parser accepts the shape the endpoint uses — an optional preamble, then parts with
 * {@code Content-Disposition} (and optional {@code Content-Type}) headers, CRLF line endings, and
 * the usual closing boundary. It does not implement every corner of RFC 7578 (nested
 * {@code multipart/mixed}, {@code filename*} decoding, transport padding, bare-LF line endings).
 * If you need those, use a reviewed parser or change the client to send a raw body.
 */
public final class MultipartParser {

    private static final int MAX_BOUNDARY_LENGTH = 70;
    private static final int MAX_HEADER_LINE_LENGTH = 8 * 1024;
    private static final int MAX_PART_HEADERS_LENGTH = 16 * 1024;
    /** Preambles are legal but pointless; cap what we are willing to read and discard before part 1. */
    private static final int MAX_PREAMBLE_BYTES = 8 * 1024;

    private static final int STATE_NEED_PART = 0;
    private static final int STATE_IN_BODY = 1;
    private static final int STATE_DONE = 2;

    private final InputStream in;
    /** {@code "--" + boundary}: what precedes the first part (after any preamble). */
    private final byte[] opening;
    /** {@code "\r\n--" + boundary}: what ends a part's body. */
    private final byte[] delimiter;
    private final int readBufferSize;
    private final byte[] buffer;
    private int pos;
    private int limit;
    private boolean eof;

    private int state;
    private String name;
    private String filename;
    private String contentType;
    private PartInputStream currentBody;

    /**
     * Creates a parser positioned after the opening boundary.
     *
     * @param in             the raw request body
     * @param boundary       the {@code boundary} parameter from the request's Content-Type
     * @param readBufferSize how many bytes to read from {@code in} at a time
     * @throws IOException if the opening boundary cannot be read
     */
    public MultipartParser(InputStream in, String boundary, int readBufferSize) throws IOException {
        this.in = Objects.requireNonNull(in, "in");
        byte[] boundaryBytes = validateBoundary(boundary);
        if (readBufferSize <= 0) {
            throw new IllegalArgumentException("readBufferSize must be positive");
        }
        this.readBufferSize = readBufferSize;
        this.opening = concat(new byte[] {'-', '-'}, boundaryBytes);
        this.delimiter = concat(new byte[] {'\r', '\n', '-', '-'}, boundaryBytes);
        // Hold-back (delimiter.length - 1) plus one full read, with a little slack for the
        // two-byte sequences read right after a delimiter.
        this.buffer = new byte[readBufferSize + delimiter.length + 8];

        // RFC 7578 allows a preamble before the first boundary; it is ignored (but bounded).
        consumeUntil(opening, "opening boundary", MAX_PREAMBLE_BYTES);
        int first = readByteRequired();
        int second = readByteRequired();
        if (first == '-' && second == '-') {
            state = STATE_DONE; // empty multipart body: "--boundary--" with no parts
        } else if (first == '\r' && second == '\n') {
            state = STATE_NEED_PART;
        } else {
            throw new InvalidUploadException(
                    "Malformed multipart body: expected CRLF or '--' after the opening boundary");
        }
    }

    /**
     * Advances to the next part, skipping the rest of the current part's body if the caller left
     * some unread. Returns {@code false} after the closing boundary.
     */
    public boolean nextPart() throws IOException {
        if (state == STATE_IN_BODY) {
            drainBody();
        }
        if (state == STATE_DONE) {
            return false;
        }
        parseHeaders();
        currentBody = new PartInputStream();
        state = STATE_IN_BODY;
        return true;
    }

    /** The {@code name} from the current part's {@code Content-Disposition} header. */
    public String name() {
        return name;
    }

    /** The {@code filename} from the current part's {@code Content-Disposition}, or {@code null}. */
    public String filename() {
        return filename;
    }

    /** The current part's {@code Content-Type} header, or {@code null} when it has none. */
    public String contentType() {
        return contentType;
    }

    /**
     * The current part's body. Reads stop cleanly at the boundary marker; reading to {@code -1}
     * advances the parser to the state where {@link #nextPart()} can be called.
     */
    public InputStream body() {
        if (state != STATE_IN_BODY || currentBody == null) {
            throw new IllegalStateException("No part body is open; call nextPart() first");
        }
        return currentBody;
    }

    /** Reads and discards whatever is left of the current part's body. */
    public void drainBody() throws IOException {
        if (state != STATE_IN_BODY) {
            return;
        }
        byte[] scratch = new byte[Math.min(readBufferSize, 8192)];
        InputStream body = currentBody;
        while (body.read(scratch, 0, scratch.length) != -1) {
            // discard; the nextPart() loop is responsible for draining unwanted parts
        }
    }

    private void parseHeaders() throws IOException {
        String disposition = null;
        String partContentType = null;
        int totalBytes = 0;
        while (true) {
            byte[] lineBytes = readHeaderLine();
            totalBytes += lineBytes.length + 2;
            if (totalBytes > MAX_PART_HEADERS_LENGTH) {
                throw new InvalidUploadException("Malformed multipart body: part headers are too large");
            }
            if (lineBytes.length == 0) {
                break;
            }
            String line = new String(lineBytes, StandardCharsets.UTF_8);
            int colon = line.indexOf(':');
            if (colon <= 0) {
                throw new InvalidUploadException(
                        "Malformed multipart part header: expected 'Name: value'");
            }
            String headerName = line.substring(0, colon).trim();
            String headerValue = line.substring(colon + 1).trim();
            if (headerName.equalsIgnoreCase("Content-Disposition")) {
                disposition = headerValue;
            } else if (headerName.equalsIgnoreCase("Content-Type")) {
                partContentType = headerValue;
            }
            // Other part headers (Content-Transfer-Encoding and friends) are ignored.
        }
        if (disposition == null) {
            throw new InvalidUploadException(
                    "Malformed multipart part: missing Content-Disposition header");
        }
        ContentDisposition parsed;
        try {
            parsed = ContentDisposition.parse(disposition);
        } catch (IllegalArgumentException e) {
            throw new InvalidUploadException("Malformed Content-Disposition header", e);
        }
        String partName = parsed.getName();
        if (partName == null || partName.isBlank()) {
            throw new InvalidUploadException(
                    "Malformed multipart part: Content-Disposition has no name");
        }
        this.name = partName;
        this.filename = parsed.getFilename();
        this.contentType = partContentType;
    }

    private byte[] readHeaderLine() throws IOException {
        ByteArrayOutputStream line = new ByteArrayOutputStream(64);
        while (true) {
            int b = readByteRequired();
            if (b == '\r') {
                int next = readByteRequired();
                if (next != '\n') {
                    throw new InvalidUploadException(
                            "Malformed multipart part header: CR not followed by LF");
                }
                return line.toByteArray();
            }
            if (b == '\n') {
                throw new InvalidUploadException(
                        "Malformed multipart part header: LF without CR (CRLF is required)");
            }
            if (line.size() >= MAX_HEADER_LINE_LENGTH) {
                throw new InvalidUploadException("Multipart part header line exceeds "
                        + MAX_HEADER_LINE_LENGTH + " bytes");
            }
            line.write(b);
        }
    }

    /**
     * Consumes bytes up to and including the first occurrence of {@code pattern}, refusing to skip
     * more than {@code maxDiscardBytes} bytes.
     */
    private void consumeUntil(byte[] pattern, String what, int maxDiscardBytes) throws IOException {
        int hold = pattern.length - 1;
        int discarded = 0;
        while (true) {
            if (pos == limit) {
                if (eof) {
                    throw new InvalidUploadException("Malformed multipart body: missing " + what);
                }
                refill();
                continue;
            }
            int idx = indexOf(buffer, pos, limit, pattern);
            if (idx >= 0) {
                discarded += idx - pos;
                if (discarded > maxDiscardBytes) {
                    throw new InvalidUploadException(
                            "Malformed multipart body: preamble exceeds " + maxDiscardBytes + " bytes");
                }
                pos = idx + pattern.length;
                return;
            }
            int available = limit - pos;
            if (available > hold) {
                int toDiscard = available - hold;
                discarded += toDiscard;
                if (discarded > maxDiscardBytes) {
                    throw new InvalidUploadException(
                            "Malformed multipart body: preamble exceeds " + maxDiscardBytes + " bytes");
                }
                pos += toDiscard; // keep only a possible partial match
            }
            if (eof) {
                throw new InvalidUploadException("Malformed multipart body: missing " + what);
            }
            refill();
        }
    }

    private int readByteRequired() throws IOException {
        while (pos == limit) {
            if (eof) {
                throw new InvalidUploadException("Malformed multipart body: unexpected end of stream");
            }
            refill();
        }
        return buffer[pos++] & 0xFF;
    }

    /**
     * Compacts the unread bytes to the front of the buffer and reads more from the request.
     * Callers only call this when the unread remainder is at most the delimiter hold-back, so there
     * is always room for a full read.
     */
    private void refill() throws IOException {
        if (pos > 0) {
            System.arraycopy(buffer, pos, buffer, 0, limit - pos);
            limit -= pos;
            pos = 0;
        }
        if (eof || limit >= buffer.length) {
            return;
        }
        int read = in.read(buffer, limit, buffer.length - limit);
        if (read < 0) {
            eof = true;
        } else {
            limit += read;
        }
    }

    private static byte[] validateBoundary(String boundary) {
        if (boundary == null || boundary.isBlank()) {
            throw new InvalidUploadException("multipart/form-data request is missing a boundary");
        }
        if (boundary.length() > MAX_BOUNDARY_LENGTH) {
            throw new InvalidUploadException("Invalid multipart boundary: longer than "
                    + MAX_BOUNDARY_LENGTH + " characters");
        }
        for (int i = 0; i < boundary.length(); i++) {
            char c = boundary.charAt(i);
            if (c < 0x20 || c > 0x7e) {
                throw new InvalidUploadException(
                        "Invalid multipart boundary: contains a control or non-ASCII character");
            }
        }
        return boundary.getBytes(StandardCharsets.US_ASCII);
    }

    private static byte[] concat(byte[] prefix, byte[] suffix) {
        byte[] result = new byte[prefix.length + suffix.length];
        System.arraycopy(prefix, 0, result, 0, prefix.length);
        System.arraycopy(suffix, 0, result, prefix.length, suffix.length);
        return result;
    }

    private static int indexOf(byte[] data, int from, int to, byte[] pattern) {
        int lastStart = to - pattern.length;
        byte first = pattern[0];
        for (int i = from; i <= lastStart; i++) {
            if (data[i] != first) {
                continue;
            }
            int j = 1;
            while (j < pattern.length && data[i + j] == pattern[j]) {
                j++;
            }
            if (j == pattern.length) {
                return i;
            }
        }
        return -1;
    }

    private static InvalidUploadException truncatedBody() {
        return new InvalidUploadException(
                "Malformed multipart body: stream ended before the closing boundary");
    }

    /**
     * A view of one part's body. Reads come from the parser's buffer; the boundary marker itself is
     * consumed (and the parser's state advanced) only after every byte before it has been handed
     * out, so the marker never leaks into the part's content.
     */
    private final class PartInputStream extends InputStream {

        private boolean ended;

        @Override
        public int read() throws IOException {
            byte[] one = new byte[1];
            int n = read(one, 0, 1);
            return n < 0 ? -1 : (one[0] & 0xFF);
        }

        @Override
        public int read(byte[] b, int off, int len) throws IOException {
            Objects.checkFromIndexSize(off, len, b.length);
            if (len == 0) {
                return 0;
            }
            if (ended) {
                return -1;
            }
            while (true) {
                if (pos == limit) {
                    if (eof) {
                        throw truncatedBody();
                    }
                    refill();
                    if (pos == limit) {
                        if (eof) {
                            throw truncatedBody();
                        }
                        continue;
                    }
                }
                int idx = indexOf(buffer, pos, limit, delimiter);
                if (idx >= 0) {
                    int available = idx - pos;
                    if (available > 0) {
                        int toCopy = Math.min(len, available);
                        System.arraycopy(buffer, pos, b, off, toCopy);
                        pos += toCopy;
                        return toCopy;
                    }
                    // We are at a candidate marker. A real delimiter is followed by CRLF or "--";
                    // anything else is boundary-like content (RFC 2046 forbids the prefix in a
                    // body, but binary and text uploads can contain it with a short boundary).
                    int afterDelimiter = idx + delimiter.length;
                    if (limit - afterDelimiter < 2 && !eof) {
                        refill(); // keep the candidate bytes; read enough to inspect its suffix
                        continue;
                    }
                    if (isDelimiterSuffix(afterDelimiter)) {
                        finishPart();
                        ended = true;
                        return -1;
                    }
                    b[off] = buffer[pos++];
                    return 1;
                }
                // No complete marker in the buffer. The last delimiter.length - 1 bytes could be
                // the start of one once more data arrives, so hold them back and emit only what is
                // provably body content.
                int available = limit - pos - (delimiter.length - 1);
                if (available > 0) {
                    int toCopy = Math.min(len, available);
                    System.arraycopy(buffer, pos, b, off, toCopy);
                    pos += toCopy;
                    return toCopy;
                }
                if (eof) {
                    throw truncatedBody();
                }
                refill();
            }
        }
    }

    /** True when the two bytes after a matched marker are {@code "--"} or CRLF. */
    private boolean isDelimiterSuffix(int afterDelimiter) {
        if (afterDelimiter + 2 > limit) {
            return false;
        }
        int first = buffer[afterDelimiter] & 0xFF;
        int second = buffer[afterDelimiter + 1] & 0xFF;
        return (first == '-' && second == '-') || (first == '\r' && second == '\n');
    }

    /** Consumes a part's boundary marker and the two bytes that say what follows it. */
    private void finishPart() throws IOException {
        pos += delimiter.length;
        int first = readByteRequired();
        int second = readByteRequired();
        if (first == '-' && second == '-') {
            state = STATE_DONE; // closing boundary: "--boundary--"
        } else if (first == '\r' && second == '\n') {
            state = STATE_NEED_PART; // another part follows
        } else {
            throw new InvalidUploadException(
                    "Malformed multipart body: expected CRLF or '--' after a part boundary");
        }
    }
}
