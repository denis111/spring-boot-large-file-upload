package dev.denis.hugeupload.legacy;

import dev.denis.hugeupload.api.UploadResult;
import dev.denis.hugeupload.support.Await;
import dev.denis.hugeupload.support.RawHttp;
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
import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Pins the failure mode of each servlet-stack demonstration endpoint, so the article's claims are
 * checked by the build rather than by the reader's good faith.
 */
@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
                "spring.servlet.multipart.max-file-size=1MB",
                "spring.servlet.multipart.max-request-size=4MB"
        })
class LegacyEndpointsTest {

    static Path storageRoot;
    static Path spoolDirectory;

    @LocalServerPort
    int port;

    private final JsonMapper jsonMapper = new JsonMapper();

    @DynamicPropertySource
    static void registerProperties(DynamicPropertyRegistry registry) throws IOException {
        storageRoot = Files.createTempDirectory("huge-upload-servlet-legacy");
        spoolDirectory = Files.createTempDirectory("huge-upload-servlet-legacy-spool");
        registry.add("upload.storage-root", storageRoot::toString);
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
    @DisplayName("request.getInputStream() in a multipart handler is already empty: the resolver read it")
    void requestInputStreamIsEmptyAfterResolverParsed() throws Exception {
        int size = 512 * 1024;
        TestMultipart multipart = new TestMultipart()
                .metadata(TestContent.metadataJson("buffered.bin"))
                .file("buffered.bin", TestContent.chunkBytes(size, 0));

        HttpResponse<String> response = TestHttp.postMultipart(port, "/api/legacy/input-stream",
                multipart);

        assertThat(response.statusCode()).isEqualTo(HttpStatus.OK.value());
        LegacyStreamResult result = jsonMapper.readValue(response.body(), LegacyStreamResult.class);
        assertThat(result.streamedBytes())
                .as("the handler's input stream has nothing left to give")
                .isZero();
        assertThat(result.partBytes())
                .as("the file was fully parsed into the container's multipart part instead")
                .isEqualTo(size);
        assertThat(TempDirs.listFiles(storageRoot)).isEmpty();
    }

    @Test
    @DisplayName("MultipartFile is capped by Spring's max-file-size (1MB here): 2MB gets 413")
    void multipartFileRejectedAboveSpringsMaxFileSize() throws Exception {
        long size = 2L * 1024 * 1024;
        TestMultipart multipart = new TestMultipart()
                .metadata(TestContent.metadataJson("too-big.bin"))
                .file("too-big.bin", size, TestContent.DEFAULT_CHUNK);

        HttpResponse<String> response = TestHttp.postMultipart(port, "/api/legacy/multipart-file",
                multipart);

        assertThat(response.statusCode()).isEqualTo(HttpStatus.CONTENT_TOO_LARGE.value());
        assertThat(TempDirs.listFiles(storageRoot)).isEmpty();
        Await.awaitEmptyDirectory(spoolDirectory, Duration.ofSeconds(10));
    }

    @Test
    @DisplayName("MultipartFile works under the limit, storing the upload it already buffered")
    void multipartFileWorksUnderTheLimit() throws Exception {
        long size = 512L * 1024;
        TestMultipart multipart = new TestMultipart()
                .metadata(TestContent.metadataJson("ok.bin"))
                .file("ok.bin", size, TestContent.DEFAULT_CHUNK);

        HttpResponse<String> response = TestHttp.postMultipart(port, "/api/legacy/multipart-file",
                multipart);

        assertThat(response.statusCode()).isEqualTo(HttpStatus.CREATED.value());
        UploadResult result = jsonMapper.readValue(response.body(), UploadResult.class);
        assertThat(result.size()).isEqualTo(size);
        assertThat(result.sha256()).isEqualTo(TestContent.sha256Hex(size, TestContent.DEFAULT_CHUNK));
        Path stored = storageRoot.resolve(result.id());
        assertThat(stored).exists();
        assertThat(TestContent.sha256OfFile(stored)).isEqualTo(result.sha256());
    }

    @Test
    @DisplayName("spools the body to a temp file before the MultipartFile handler runs")
    void spoolsTheBodyBeforeTheHandlerRuns() throws Exception {
        int size = 512 * 1024;
        TestMultipart multipart = new TestMultipart()
                .metadata(TestContent.metadataJson("spooled.bin"))
                .file("spooled.bin", TestContent.chunkBytes(size, 0));
        byte[] body = multipart.bytes();

        RawHttp http = RawHttp.connect(port);
        try {
            http.sendPostHeaders("/api/legacy/multipart-file", multipart.contentTypeHeader(),
                    multipart.length());
            // Send headers, the metadata part and half the file, then stop.
            http.write(body, 0, 256 * 1024);
            http.flush();

            Path spooled = Await.awaitAnyNonEmptyFile(spoolDirectory, Duration.ofSeconds(30));
            assertThat(spooled)
                    .as("Tomcat writes the part to the multipart temp directory while it arrives")
                    .exists();
            assertThat(Files.size(spooled)).isGreaterThan(0);
            assertThat(TempDirs.listFiles(storageRoot))
                    .as("the controller has not run yet: nothing is in storage")
                    .isEmpty();

            http.abort();
            Await.awaitEmptyDirectory(spoolDirectory, Duration.ofSeconds(10));
        } finally {
            http.close();
        }
    }

    @Test
    @DisplayName("malformed metadata on the MultipartFile endpoint is a 400 problem detail")
    void malformedMetadataIsRejectedOnLegacyEndpoint() throws Exception {
        TestMultipart multipart = new TestMultipart()
                .metadata("{not json")
                .file("bad.bin", new byte[1024]);

        HttpResponse<String> response = TestHttp.postBytes(port, "/api/legacy/multipart-file",
                multipart.contentTypeHeader(), multipart.bytes());

        assertThat(response.statusCode()).isEqualTo(HttpStatus.BAD_REQUEST.value());
        assertThat(response.body()).contains("metadata");
    }
}
