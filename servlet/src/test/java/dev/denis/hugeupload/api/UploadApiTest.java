package dev.denis.hugeupload.api;

import dev.denis.hugeupload.support.TempDirs;
import dev.denis.hugeupload.support.TestContent;
import dev.denis.hugeupload.support.TestHttp;
import dev.denis.hugeupload.support.TestMultipart;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.http.HttpStatus;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import tools.jackson.databind.json.JsonMapper;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Behaviour of the streaming endpoint against a real Tomcat server.
 *
 * <p>The client is a real HTTP client: for the happy path it streams the multipart body as a chunked
 * request, with no {@code Content-Length}, because a declared length is optional and not trusted.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class UploadApiTest {

    static Path storageRoot;
    static Path spoolDirectory;

    @LocalServerPort
    int port;

    private final JsonMapper jsonMapper = new JsonMapper();

    @DynamicPropertySource
    static void registerProperties(DynamicPropertyRegistry registry) throws IOException {
        storageRoot = Files.createTempDirectory("huge-upload-servlet-api");
        spoolDirectory = Files.createTempDirectory("huge-upload-servlet-api-spool");
        registry.add("upload.storage-root", storageRoot::toString);
        // Where Spring's multipart resolver would spool parts. The streaming servlet must never
        // touch it.
        registry.add("spring.servlet.multipart.location", spoolDirectory::toString);
    }

    @BeforeEach
    void clearStorageBeforeTest() {
        TempDirs.deleteRecursively(storageRoot);
    }

    @AfterEach
    void clearStorage() {
        TempDirs.deleteRecursively(storageRoot);
    }

    @AfterAll
    static void cleanUpTempDirectories() {
        TempDirs.deleteRecursively(storageRoot);
        TempDirs.deleteRecursively(spoolDirectory);
    }

    @Test
    @DisplayName("stores a chunked upload, writes it under a server key and reports a matching digest")
    void storesUploadAndReportsDigest() throws Exception {
        long size = 8L * 1024 * 1024;
        String expectedDigest = TestContent.sha256Hex(size, TestContent.DEFAULT_CHUNK);
        TestMultipart multipart = new TestMultipart()
                .metadata(TestContent.metadataJson("video.mp4"))
                .file("video.mp4", size, TestContent.DEFAULT_CHUNK);

        HttpResponse<String> response = TestHttp.postMultipart(port, "/api/upload", multipart);

        assertThat(response.statusCode()).isEqualTo(HttpStatus.CREATED.value());
        assertThat(response.headers().firstValue("Content-Type").orElse(""))
                .startsWith("application/json");
        UploadResult result = jsonMapper.readValue(response.body(), UploadResult.class);
        assertThat(result.size()).isEqualTo(size);
        assertThat(result.filename()).isEqualTo("video.mp4");
        assertThat(result.sha256()).isEqualTo(expectedDigest);

        Path stored = storageRoot.resolve(result.id());
        assertThat(stored).exists();
        assertThat(TestContent.sha256OfFile(stored)).isEqualTo(expectedDigest);
        assertThat(stored.getFileName().toString()).doesNotEndWith(".part");
        assertThat(TempDirs.listFiles(storageRoot)).containsExactly(stored);
        assertThat(TempDirs.listFiles(spoolDirectory)).isEmpty();
    }

    @Test
    @DisplayName("accepts metadata sent with an explicit JSON content type")
    void acceptsTypedMetadataPart() throws Exception {
        TestMultipart multipart = new TestMultipart()
                .metadata(TestContent.metadataJson("typed.bin"), "application/json")
                .file("typed.bin", 1024 * 1024, TestContent.DEFAULT_CHUNK);

        HttpResponse<String> response = TestHttp.postMultipart(port, "/api/upload", multipart);

        assertThat(response.statusCode()).isEqualTo(HttpStatus.CREATED.value());
        UploadResult result = jsonMapper.readValue(response.body(), UploadResult.class);
        assertThat(result.filename()).isEqualTo("typed.bin");
    }

    @Test
    @DisplayName("accepts a quoted boundary parameter in the Content-Type header")
    void acceptsQuotedBoundary() throws Exception {
        TestMultipart multipart = new TestMultipart()
                .metadata(TestContent.metadataJson("quoted.bin"))
                .file("quoted.bin", 64 * 1024, TestContent.DEFAULT_CHUNK);
        String contentType = "multipart/form-data; boundary=\"" + multipart.boundary() + "\"";

        HttpResponse<String> response = TestHttp.postBytes(port, "/api/upload", contentType,
                multipart.bytes());

        assertThat(response.statusCode()).isEqualTo(HttpStatus.CREATED.value());
    }

    @Test
    @DisplayName("rejects an unexpected part and rolls back a file that was already committed")
    void rejectsUnexpectedPartAndRollsBackCommittedFile() throws Exception {
        TestMultipart multipart = new TestMultipart()
                .metadata(TestContent.metadataJson("with-extra.bin"))
                .file("with-extra.bin", 256 * 1024, TestContent.DEFAULT_CHUNK)
                .part("extra", null, "text/plain", "unexpected".getBytes(StandardCharsets.UTF_8));

        HttpResponse<String> response = TestHttp.postMultipart(port, "/api/upload", multipart);

        assertThat(response.statusCode()).isEqualTo(HttpStatus.BAD_REQUEST.value());
        assertThat(response.body()).contains("Unexpected multipart part");
        assertThat(TempDirs.listFiles(storageRoot))
                .as("the committed file is removed when a later part is rejected")
                .isEmpty();
    }

    @Test
    @DisplayName("rejects a request with more parts than upload.max-parts")
    void rejectsRequestsWithTooManyParts() throws Exception {
        TestMultipart multipart = new TestMultipart();
        for (int i = 0; i < 9; i++) {
            multipart.metadata(TestContent.metadataJson("part-" + i + ".bin"));
        }

        HttpResponse<String> response = TestHttp.postMultipart(port, "/api/upload", multipart);

        assertThat(response.statusCode()).isEqualTo(HttpStatus.BAD_REQUEST.value());
        assertThat(response.body()).contains("more than 8 parts");
        assertThat(TempDirs.listFiles(storageRoot)).isEmpty();
    }

    @Test
    @DisplayName("rejects a file part that arrives before its metadata")
    void rejectsFileBeforeMetadata() throws Exception {
        TestMultipart multipart = new TestMultipart()
                .file("big.bin", TestContent.chunkBytes(4096, 0))
                .metadata(TestContent.metadataJson("big.bin"));

        HttpResponse<String> response = TestHttp.postMultipart(port, "/api/upload", multipart);

        assertThat(response.statusCode()).isEqualTo(HttpStatus.BAD_REQUEST.value());
        assertThat(response.body()).contains("metadata");
        assertThat(TempDirs.listFiles(storageRoot)).isEmpty();
    }

    @Test
    @DisplayName("rejects malformed metadata with a 400 that says what to send")
    void rejectsMalformedMetadata() throws Exception {
        TestMultipart multipart = new TestMultipart()
                .metadata("{not json")
                .file("big.bin", 4096, TestContent.DEFAULT_CHUNK);

        HttpResponse<String> response = TestHttp.postMultipart(port, "/api/upload", multipart);

        assertThat(response.statusCode()).isEqualTo(HttpStatus.BAD_REQUEST.value());
        assertThat(response.body()).contains("metadata");
        assertThat(TempDirs.listFiles(storageRoot)).isEmpty();
    }

    @Test
    @DisplayName("rejects metadata whose JSON is the literal null, and a blank filename")
    void rejectsNullMetadataAndBlankFilename() throws Exception {
        TestMultipart nullMetadata = new TestMultipart()
                .metadata("null")
                .file("big.bin", 4096, TestContent.DEFAULT_CHUNK);
        HttpResponse<String> nullResponse = TestHttp.postMultipart(port, "/api/upload", nullMetadata);
        assertThat(nullResponse.statusCode()).isEqualTo(HttpStatus.BAD_REQUEST.value());
        assertThat(nullResponse.body()).contains("metadata");

        TestMultipart blankName = new TestMultipart()
                .metadata("{\"filename\":\"   \",\"contentType\":\"application/octet-stream\"}")
                .file("big.bin", 4096, TestContent.DEFAULT_CHUNK);
        HttpResponse<String> blankResponse = TestHttp.postMultipart(port, "/api/upload", blankName);
        assertThat(blankResponse.statusCode()).isEqualTo(HttpStatus.BAD_REQUEST.value());
        assertThat(blankResponse.body()).contains("filename");
        assertThat(TempDirs.listFiles(storageRoot)).isEmpty();
    }

    @Test
    @DisplayName("rejects oversized metadata with 413 without waiting for a file part")
    void rejectsOversizedMetadata() throws Exception {
        String oversized = "{\"filename\":\"" + "a".repeat(100_000)
                + "\",\"contentType\":\"application/octet-stream\"}";
        TestMultipart multipart = new TestMultipart().metadata(oversized);

        HttpResponse<String> response = TestHttp.postBytes(port, "/api/upload",
                multipart.contentTypeHeader(), multipart.bytes());

        assertThat(response.statusCode()).isEqualTo(HttpStatus.CONTENT_TOO_LARGE.value());
        assertThat(response.body()).contains("metadata");
        assertThat(TempDirs.listFiles(storageRoot)).isEmpty();
    }

    @Test
    @DisplayName("rejects a request with no file part")
    void rejectsRequestWithoutFilePart() throws Exception {
        TestMultipart multipart = new TestMultipart()
                .metadata(TestContent.metadataJson("nothing.bin"));

        HttpResponse<String> response = TestHttp.postMultipart(port, "/api/upload", multipart);

        assertThat(response.statusCode()).isEqualTo(HttpStatus.BAD_REQUEST.value());
        assertThat(response.body()).contains("file");
        assertThat(TempDirs.listFiles(storageRoot)).isEmpty();
    }

    @Test
    @DisplayName("rejects a truncated multipart body with 400 and leaves no partial file")
    void rejectsTruncatedMultipart() throws Exception {
        TestMultipart multipart = new TestMultipart()
                .metadata(TestContent.metadataJson("truncated.bin"))
                .file("truncated.bin", 512 * 1024, TestContent.DEFAULT_CHUNK)
                .noClosingBoundary();

        HttpResponse<String> response = TestHttp.postMultipart(port, "/api/upload", multipart);

        assertThat(response.statusCode()).isEqualTo(HttpStatus.BAD_REQUEST.value());
        assertThat(response.body()).contains("closing boundary");
        assertThat(TempDirs.listFiles(storageRoot)).isEmpty();
    }

    @Test
    @DisplayName("never builds a storage path from the client filename")
    void sanitizesHostileFilename() throws Exception {
        TestMultipart multipart = new TestMultipart()
                .metadata(TestContent.metadataJson("../../etc/passwd"))
                .file("../../etc/passwd", TestContent.chunkBytes(4096, 0));

        HttpResponse<String> response = TestHttp.postMultipart(port, "/api/upload", multipart);

        assertThat(response.statusCode()).isEqualTo(HttpStatus.CREATED.value());
        UploadResult result = jsonMapper.readValue(response.body(), UploadResult.class);
        assertThat(result.filename()).isEqualTo(".._.._etc_passwd");
        assertThat(result.id()).doesNotContain("/", "\\", "..");
        Path stored = storageRoot.resolve(result.id());
        assertThat(stored).exists();
        assertThat(TempDirs.listFiles(storageRoot)).containsExactly(stored);
    }

    @Test
    @DisplayName("rejects non-multipart content types with 415 and a missing boundary with 400")
    void rejectsUnsupportedContentTypeAndMissingBoundary() throws Exception {
        HttpResponse<String> wrongType = TestHttp.postBytes(port, "/api/upload",
                "application/octet-stream", new byte[16]);
        assertThat(wrongType.statusCode()).isEqualTo(HttpStatus.UNSUPPORTED_MEDIA_TYPE.value());

        HttpResponse<String> noType = TestHttp.postBytes(port, "/api/upload", null, new byte[16]);
        assertThat(noType.statusCode()).isEqualTo(HttpStatus.UNSUPPORTED_MEDIA_TYPE.value());

        HttpResponse<String> noBoundary = TestHttp.postBytes(port, "/api/upload",
                "multipart/form-data", new byte[16]);
        assertThat(noBoundary.statusCode()).isEqualTo(HttpStatus.BAD_REQUEST.value());
        assertThat(noBoundary.body()).contains("boundary");
    }

    @Test
    @DisplayName("rolls back a committed file when a later part is malformed")
    void rollsBackCommittedFileWhenALaterPartIsMalformed() throws Exception {
        byte[] head = new TestMultipart()
                .metadata(TestContent.metadataJson("rollback.bin"))
                .file("rollback.bin", TestContent.chunkBytes(4096, 0))
                .noClosingBoundary()
                .bytes();
        ByteArrayOutputStream body = new ByteArrayOutputStream();
        body.write(head);
        // A trailing part with no Content-Disposition: the file is already committed by the time
        // the parser rejects it, so the service must remove the committed object.
        body.write(("\r\n--" + TestMultipart.DEFAULT_BOUNDARY + "\r\n"
                + "Content-Type: text/plain\r\n\r\n"
                + "garbage\r\n--" + TestMultipart.DEFAULT_BOUNDARY + "--\r\n")
                .getBytes(StandardCharsets.US_ASCII));

        HttpResponse<String> response = TestHttp.postBytes(port, "/api/upload",
                new TestMultipart().contentTypeHeader(), body.toByteArray());

        assertThat(response.statusCode()).isEqualTo(HttpStatus.BAD_REQUEST.value());
        assertThat(response.body()).contains("Content-Disposition");
        assertThat(TempDirs.listFiles(storageRoot))
                .as("the committed file is removed when the request does not complete")
                .isEmpty();
    }

    @Test
    @DisplayName("accepts POST only, and Spring MVC still serves the demo page")
    void rejectsOtherMethodsAndServesStaticPage() throws Exception {
        HttpResponse<String> getUpload = TestHttp.get(port, "/api/upload");
        assertThat(getUpload.statusCode()).isEqualTo(HttpStatus.METHOD_NOT_ALLOWED.value());
        assertThat(getUpload.headers().firstValue("Allow")).contains("POST");

        HttpResponse<String> page = TestHttp.get(port, "/");
        assertThat(page.statusCode()).isEqualTo(HttpStatus.OK.value());
        assertThat(page.body()).contains("Streaming upload");
    }
}
