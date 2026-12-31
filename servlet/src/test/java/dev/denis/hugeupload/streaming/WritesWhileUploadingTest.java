package dev.denis.hugeupload.streaming;

import dev.denis.hugeupload.api.UploadResult;
import dev.denis.hugeupload.support.Await;
import dev.denis.hugeupload.support.RawHttp;
import dev.denis.hugeupload.support.TempDirs;
import dev.denis.hugeupload.support.TestContent;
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
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The claim this project exists to support: the upload is written as it arrives, rather than after
 * the whole body has landed.
 *
 * <p>The test is deliberately adversarial. The client sends part of the body and then <em>stops</em>,
 * refusing to send the rest until it has observed bytes on disk on the server side. A server that
 * buffers the request — {@code MultipartFile}, the multipart resolver, a {@code MultipartBody} read
 * into memory, anything of that family — can never satisfy it, because it will not write anything
 * until the request body is complete, and the client will not complete the body until it sees a
 * write. The test fails by timing out rather than by passing for the wrong reason.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class WritesWhileUploadingTest {

    private static final Duration FILE_WAIT = Duration.ofSeconds(30);
    private static final int CHUNK = 64 * 1024;

    static Path storageRoot;

    @LocalServerPort
    int port;

    @DynamicPropertySource
    static void registerProperties(DynamicPropertyRegistry registry) throws IOException {
        storageRoot = Files.createTempDirectory("huge-upload-servlet-streaming");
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
    @DisplayName("bytes are on disk before the client has finished sending")
    void writesToStorageBeforeTheClientFinishesSending() throws Exception {
        long total = 4L * 1024 * 1024;
        TestMultipart multipart = new TestMultipart()
                .metadata(TestContent.metadataJson("streamed.bin"))
                .file("streamed.bin", total, CHUNK);
        byte[] body = multipart.bytes();
        int prefixLength = 512 * 1024; // metadata + part of the file, well short of the whole body

        try (RawHttp http = RawHttp.connect(port)) {
            http.sendPostHeaders("/api/upload", multipart.contentTypeHeader(), multipart.length());
            http.write(body, 0, prefixLength);
            http.flush();

            long bytesOnDiskMidUpload = Await.awaitPartialFile(storageRoot, FILE_WAIT);
            assertThat(bytesOnDiskMidUpload)
                    .as("bytes on disk while the client was still holding back the rest")
                    .isGreaterThan(0)
                    .isLessThan(total);

            http.write(body, prefixLength, body.length - prefixLength);
            http.flush();
            RawHttp.Response response = http.readResponse();

            assertThat(response.status()).isEqualTo(HttpStatus.CREATED.value());
            UploadResult result = new JsonMapper().readValue(response.bodyText(), UploadResult.class);
            assertThat(result.size()).isEqualTo(total);
            assertThat(result.sha256()).isEqualTo(TestContent.sha256Hex(total, CHUNK));
        }
    }
}
