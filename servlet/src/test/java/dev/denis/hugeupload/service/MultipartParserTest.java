package dev.denis.hugeupload.service;

import dev.denis.hugeupload.error.InvalidUploadException;
import dev.denis.hugeupload.support.TestContent;
import dev.denis.hugeupload.support.TestMultipart;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * The parser is the one piece of hand-written protocol code in the module, so it gets tested in
 * isolation: boundary markers split across refills, content that ends in CRLF or contains partial
 * markers, and malformed framing on every path.
 */
class MultipartParserTest {

    private record ParsedPart(String name, String filename, String contentType, byte[] content) {
    }

    private static List<ParsedPart> parse(InputStream in, String boundary, int bufferSize)
            throws IOException {
        MultipartParser parser = new MultipartParser(in, boundary, bufferSize);
        List<ParsedPart> parts = new ArrayList<>();
        while (parser.nextPart()) {
            byte[] content = parser.body().readAllBytes();
            parts.add(new ParsedPart(parser.name(), parser.filename(), parser.contentType(), content));
        }
        return parts;
    }

    private static byte[] trickyContent(String boundary) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        // Every byte value, to make sure nothing is treated as text or translated.
        for (int i = 0; i < 1024; i++) {
            out.write(i & 0xFF);
        }
        String partials = "line\r\nline2\r\n--not-the-boundary\r\n"
                + "\r\n--" + boundary.substring(0, boundary.length() - 1) + "\r\n"
                + "\r\n--" + boundary + "-chapter\r\n"
                + "\r\n--" + boundary + "x\r\n"
                + "x--" + boundary + "x\r\n"
                + "ends with crlf\r\n";
        byte[] partialBytes = partials.getBytes(StandardCharsets.ISO_8859_1);
        out.write(partialBytes, 0, partialBytes.length);
        return out.toByteArray();
    }

    /**
     * Read sizes from 1 byte through 8KB: every size from 1 to 16 and a spread of larger ones,
     * including sizes larger than a 64KB parser buffer's read window.
     */
    static Stream<Arguments> readSizes() {
        List<Arguments> arguments = new ArrayList<>();
        for (int readSize = 1; readSize <= 16; readSize++) {
            arguments.add(Arguments.of(readSize, 7));
        }
        arguments.add(Arguments.of(31, 16));
        arguments.add(Arguments.of(64, 64));
        arguments.add(Arguments.of(257, 128));
        arguments.add(Arguments.of(1024, 4096));
        arguments.add(Arguments.of(8192, 65536));
        return arguments.stream();
    }

    @ParameterizedTest(name = "max read {0} bytes, parser buffer {1} bytes")
    @MethodSource("readSizes")
    @DisplayName("parses metadata and file exactly when reads and refills split the boundary")
    void parsesAcrossArbitraryReadBoundaries(int maxRead, int bufferSize) throws IOException {
        String boundary = "----BoundaryForParserTests1234567890";
        byte[] file = trickyContent(boundary);
        String metadata = TestContent.metadataJson("tricky.bin");
        byte[] body = new TestMultipart(boundary)
                .metadata(metadata)
                .file("tricky.bin", file)
                .bytes();

        List<ParsedPart> parts = parse(new TrickleInputStream(body, maxRead), boundary, bufferSize);

        assertThat(parts).hasSize(2);
        assertThat(parts.get(0).name()).isEqualTo("metadata");
        assertThat(parts.get(0).filename()).isNull();
        assertThat(parts.get(0).contentType()).isNull();
        assertThat(parts.get(0).content()).isEqualTo(metadata.getBytes(StandardCharsets.UTF_8));

        assertThat(parts.get(1).name()).isEqualTo("file");
        assertThat(parts.get(1).filename()).isEqualTo("tricky.bin");
        assertThat(parts.get(1).contentType()).isEqualTo("application/octet-stream");
        assertThat(parts.get(1).content()).isEqualTo(file);
    }

    @Test
    @DisplayName("reads a part with a Content-Type header and an empty body")
    void handlesTypedMetadataAndEmptyFile() throws IOException {
        String metadata = TestContent.metadataJson("empty.bin");
        byte[] body = new TestMultipart()
                .metadata(metadata, "application/json")
                .file("empty.bin", new byte[0])
                .bytes();

        List<ParsedPart> parts = parse(new ByteArrayInputStream(body),
                TestMultipart.DEFAULT_BOUNDARY, 64);

        assertThat(parts).hasSize(2);
        assertThat(parts.get(0).contentType()).isEqualTo("application/json");
        assertThat(parts.get(0).content()).isEqualTo(metadata.getBytes(StandardCharsets.UTF_8));
        assertThat(parts.get(1).content()).isEmpty();
    }

    @Test
    @DisplayName("skips a preamble before the opening boundary")
    void skipsPreamble() throws IOException {
        byte[] multipart = new TestMultipart()
                .metadata(TestContent.metadataJson("a.bin"))
                .file("a.bin", "hello".getBytes(StandardCharsets.UTF_8))
                .bytes();
        ByteArrayOutputStream body = new ByteArrayOutputStream();
        body.write("this is a preamble and is ignored\r\n".getBytes(StandardCharsets.UTF_8));
        body.write(multipart);

        List<ParsedPart> parts = parse(new ByteArrayInputStream(body.toByteArray()),
                TestMultipart.DEFAULT_BOUNDARY, 64);

        assertThat(parts).hasSize(2);
        assertThat(parts.get(1).content()).isEqualTo("hello".getBytes(StandardCharsets.UTF_8));
    }

    @Test
    @DisplayName("accepts an empty multipart body (closing boundary only)")
    void acceptsNoParts() throws IOException {
        String boundary = "----EmptyBoundary";
        byte[] body = ("--" + boundary + "--\r\n").getBytes(StandardCharsets.US_ASCII);

        assertThat(parse(new ByteArrayInputStream(body), boundary, 64)).isEmpty();
    }

    @Test
    @DisplayName("fails with a clear error when the closing boundary never arrives")
    void rejectsMissingClosingBoundary() {
        byte[] body = new TestMultipart()
                .metadata(TestContent.metadataJson("a.bin"))
                .file("a.bin", "abc".getBytes(StandardCharsets.UTF_8))
                .noClosingBoundary()
                .bytes();

        assertThatThrownBy(() -> parse(new ByteArrayInputStream(body),
                TestMultipart.DEFAULT_BOUNDARY, 64))
                .isInstanceOf(InvalidUploadException.class)
                .hasMessageContaining("closing boundary");
    }

    @Test
    @DisplayName("treats boundary-like lines without a valid suffix as part content")
    void treatsBoundaryLikeLinesWithoutSuffixAsContent() throws IOException {
        String boundary = "B";
        byte[] content = "abc\r\n--B-chapter\r\n--Bxy\r\ndef".getBytes(StandardCharsets.ISO_8859_1);
        byte[] body = new TestMultipart(boundary).file("notes.txt", content).bytes();

        // Split every byte so the lookahead for the two bytes after a candidate marker is forced.
        List<ParsedPart> parts = parse(new TrickleInputStream(body, 1), boundary, 7);

        assertThat(parts).hasSize(1);
        assertThat(parts.get(0).content()).isEqualTo(content);
    }

    @Test
    @DisplayName("rejects a preamble longer than the parser's ceiling")
    void rejectsOversizedPreamble() {
        byte[] multipart = new TestMultipart()
                .metadata(TestContent.metadataJson("a.bin"))
                .bytes();
        ByteArrayOutputStream body = new ByteArrayOutputStream();
        body.writeBytes("x".repeat(8 * 1024 + 1).getBytes(StandardCharsets.US_ASCII));
        body.writeBytes(multipart);

        assertThatThrownBy(() -> parse(new ByteArrayInputStream(body.toByteArray()),
                TestMultipart.DEFAULT_BOUNDARY, 64))
                .isInstanceOf(InvalidUploadException.class)
                .hasMessageContaining("preamble");
    }

    @Test
    @DisplayName("rejects a part with no Content-Disposition header")
    void rejectsMissingContentDisposition() {
        byte[] body = ("--B\r\nContent-Type: text/plain\r\n\r\nabc\r\n--B--\r\n")
                .getBytes(StandardCharsets.US_ASCII);

        assertThatThrownBy(() -> parse(new ByteArrayInputStream(body), "B", 64))
                .isInstanceOf(InvalidUploadException.class)
                .hasMessageContaining("Content-Disposition");
    }

    @Test
    @DisplayName("requires CRLF line endings in part headers")
    void rejectsBareLfInHeaders() {
        byte[] body = ("--B\r\nContent-Disposition: form-data; name=\"file\"\n\nabc\r\n--B--\r\n")
                .getBytes(StandardCharsets.US_ASCII);

        assertThatThrownBy(() -> parse(new ByteArrayInputStream(body), "B", 64))
                .isInstanceOf(InvalidUploadException.class)
                .hasMessageContaining("LF without CR");
    }

    @Test
    @DisplayName("rejects boundaries that are missing, too long, or not printable ASCII")
    void rejectsInvalidBoundary() {
        InputStream empty = new ByteArrayInputStream(new byte[0]);

        assertThatThrownBy(() -> new MultipartParser(empty, null, 64))
                .isInstanceOf(InvalidUploadException.class)
                .hasMessageContaining("boundary");
        assertThatThrownBy(() -> new MultipartParser(empty, "   ", 64))
                .isInstanceOf(InvalidUploadException.class)
                .hasMessageContaining("boundary");
        assertThatThrownBy(() -> new MultipartParser(empty, "x".repeat(71), 64))
                .isInstanceOf(InvalidUploadException.class)
                .hasMessageContaining("longer than");
        assertThatThrownBy(() -> new MultipartParser(empty, "bad\nboundary", 64))
                .isInstanceOf(InvalidUploadException.class)
                .hasMessageContaining("control or non-ASCII");
    }

    /** Delivers at most {@code maxRead} bytes per {@code read} call, to force splits everywhere. */
    private static final class TrickleInputStream extends InputStream {

        private final byte[] data;
        private final int maxRead;
        private int position;

        private TrickleInputStream(byte[] data, int maxRead) {
            this.data = data;
            this.maxRead = maxRead;
        }

        @Override
        public int read() {
            return position >= data.length ? -1 : (data[position++] & 0xFF);
        }

        @Override
        public int read(byte[] b, int off, int len) {
            if (len == 0) {
                return 0;
            }
            if (position >= data.length) {
                return -1;
            }
            int toCopy = Math.min(len, Math.min(maxRead, data.length - position));
            System.arraycopy(data, position, b, off, toCopy);
            position += toCopy;
            return toCopy;
        }
    }
}
