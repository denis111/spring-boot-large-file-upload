package dev.denis.hugeupload.api;

import dev.denis.hugeupload.support.Await;
import dev.denis.hugeupload.support.RawHttp;
import dev.denis.hugeupload.support.TempDirs;
import dev.denis.hugeupload.support.TestContent;
import dev.denis.hugeupload.support.TestHttp;
import dev.denis.hugeupload.support.TestMultipart;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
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
 * The thread-budget policy: each blocking upload holds a slot (and a Tomcat worker thread) for its
 * whole duration, and an upload attempted while every slot is busy is rejected immediately with 503
 * rather than queued.
 *
 * <p>With {@code upload.max-concurrent-uploads=1}, the test parks one upload mid-body, tries a
 * second, then lets the first finish and verifies the slot is released.
 */
@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = "upload.max-concurrent-uploads=1")
class ConcurrencyGateTest {

    private static final Duration FILE_WAIT = Duration.ofSeconds(30);
    private static final int CHUNK = 64 * 1024;

    static Path storageRoot;

    @LocalServerPort
    int port;

    @DynamicPropertySource
    static void registerProperties(DynamicPropertyRegistry registry) throws IOException {
        storageRoot = Files.createTempDirectory("huge-upload-servlet-concurrency");
        registry.add("upload.storage-root", storageRoot::toString);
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
    @DisplayName("rejects the second concurrent upload with 503, then accepts new uploads once free")
    void rejectsWhenAllUploadSlotsAreBusyAndReleasesThem() throws Exception {
        long total = 2L * 1024 * 1024;
        TestMultipart first = new TestMultipart()
                .metadata(TestContent.metadataJson("first.bin"))
                .file("first.bin", total, CHUNK);
        byte[] body = first.bytes();
        int prefixLength = 256 * 1024;

        try (RawHttp http = RawHttp.connect(port)) {
            http.sendPostHeaders("/api/upload", first.contentTypeHeader(), first.length());
            http.write(body, 0, prefixLength);
            http.flush();
            // The .part file means the server is inside the first upload, holding the only slot.
            Await.awaitPartialFile(storageRoot, FILE_WAIT);

            TestMultipart second = new TestMultipart()
                    .metadata(TestContent.metadataJson("second.bin"))
                    .file("second.bin", TestContent.chunkBytes(8 * 1024, 0));
            HttpResponse<String> rejected = TestHttp.postBytes(port, "/api/upload",
                    second.contentTypeHeader(), second.bytes());

            assertThat(rejected.statusCode()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE.value());
            assertThat(rejected.headers().firstValue("Retry-After")).contains("5");
            assertThat(rejected.body()).contains("Too many uploads");

            // Finish the first upload: the slot is released, and it succeeds on its own merits.
            http.write(body, prefixLength, body.length - prefixLength);
            http.flush();
            RawHttp.Response finished = http.readResponse();
            assertThat(finished.status()).isEqualTo(HttpStatus.CREATED.value());
            UploadResult result = new JsonMapper().readValue(finished.bodyText(), UploadResult.class);
            assertThat(result.size()).isEqualTo(total);
            assertThat(result.sha256()).isEqualTo(TestContent.sha256Hex(total, CHUNK));
        }

        TestMultipart third = new TestMultipart()
                .metadata(TestContent.metadataJson("third.bin"))
                .file("third.bin", TestContent.chunkBytes(16 * 1024, 0));
        HttpResponse<String> accepted = TestHttp.postBytes(port, "/api/upload",
                third.contentTypeHeader(), third.bytes());
        assertThat(accepted.statusCode()).isEqualTo(HttpStatus.CREATED.value());
    }
}
