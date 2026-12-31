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

import java.io.IOException;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The application's own {@code upload.max-bytes} ceiling, enforced while the file part is still
 * arriving. Spring's multipart limits are untouched defaults here; they do not apply to this
 * endpoint.
 */
@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = "upload.max-bytes=2MB")
class UploadLimitsTest {

    static Path storageRoot;

    @LocalServerPort
    int port;

    private final JsonMapper jsonMapper = new JsonMapper();

    @DynamicPropertySource
    static void registerProperties(DynamicPropertyRegistry registry) throws IOException {
        storageRoot = Files.createTempDirectory("huge-upload-servlet-limits");
        registry.add("upload.storage-root", storageRoot::toString);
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
    static void cleanUpTempDirectory() {
        TempDirs.deleteRecursively(storageRoot);
    }

    @Test
    @DisplayName("accepts a file exactly at the limit; the limit counts file bytes, not framing")
    void acceptsUploadExactlyAtLimit() throws Exception {
        long size = 2L * 1024 * 1024;
        TestMultipart multipart = new TestMultipart()
                .metadata(TestContent.metadataJson("exact.bin"))
                .file("exact.bin", size, TestContent.DEFAULT_CHUNK);

        HttpResponse<String> response = TestHttp.postMultipart(port, "/api/upload", multipart);

        assertThat(response.statusCode()).isEqualTo(HttpStatus.CREATED.value());
        UploadResult result = jsonMapper.readValue(response.body(), UploadResult.class);
        assertThat(result.size()).isEqualTo(size);
        assertThat(result.sha256()).isEqualTo(TestContent.sha256Hex(size, TestContent.DEFAULT_CHUNK));
    }

    @Test
    @DisplayName("rejects an oversized upload mid-stream with 413 and leaves no partial file")
    void rejectsOversizedUploadAndLeavesNoPartialFile() throws Exception {
        long size = 2L * 1024 * 1024 + 256 * 1024;
        TestMultipart multipart = new TestMultipart()
                .metadata(TestContent.metadataJson("too-big.bin"))
                .file("too-big.bin", TestContent.chunkBytes((int) size, 0));

        HttpResponse<String> response = TestHttp.postBytes(port, "/api/upload",
                multipart.contentTypeHeader(), multipart.bytes());

        assertThat(response.statusCode()).isEqualTo(HttpStatus.CONTENT_TOO_LARGE.value());
        assertThat(response.body()).contains("Upload too large");
        assertThat(TempDirs.listFiles(storageRoot)).isEmpty();
    }

    @Test
    @DisplayName("rejects a request whose parts together exceed the total request ceiling")
    void rejectsRequestExceedingTotalCeiling() throws Exception {
        // Each part is within its own limit: metadata is ~60KB (< 64KB), the file is 2MB (== max),
        // and there are 8 parts (== max-parts). Together they exceed max-bytes + max-metadata-bytes
        // + 64KB framing allowance, so the request-wide ceiling must reject the upload mid-file.
        String paddedMetadata = TestContent.metadataJson("padded.bin") + " ".repeat(60_000);
        TestMultipart multipart = new TestMultipart();
        for (int i = 0; i < 7; i++) {
            multipart.metadata(paddedMetadata);
        }
        multipart.file("padded.bin", 2L * 1024 * 1024, TestContent.DEFAULT_CHUNK);

        HttpResponse<String> response = TestHttp.postBytes(port, "/api/upload",
                multipart.contentTypeHeader(), multipart.bytes());

        assertThat(response.statusCode()).isEqualTo(HttpStatus.CONTENT_TOO_LARGE.value());
        assertThat(response.body()).contains("ceiling");
        assertThat(TempDirs.listFiles(storageRoot)).isEmpty();
    }
}
