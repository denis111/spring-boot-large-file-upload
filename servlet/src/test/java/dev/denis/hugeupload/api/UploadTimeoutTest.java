package dev.denis.hugeupload.api;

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

import java.io.IOException;
import java.net.SocketTimeoutException;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Bounds on how long an upload may occupy a worker thread and a permit.
 *
 * <p>Two different attacks need two different limits: a client that stops sending altogether is
 * ended by Tomcat's upload stall timeout ({@code upload.read-stall-timeout}), while a client that
 * trickles a byte at a time to keep every individual read alive is ended by the wall-clock deadline
 * ({@code upload.max-duration}). Both must release the permit and clean up the partial file.
 */
@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
                "upload.max-duration=1500ms",
                "upload.read-stall-timeout=1000ms"
        })
class UploadTimeoutTest {

    static Path storageRoot;

    @LocalServerPort
    int port;

    @DynamicPropertySource
    static void registerProperties(DynamicPropertyRegistry registry) throws IOException {
        storageRoot = Files.createTempDirectory("huge-upload-servlet-timeout");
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
    @DisplayName("aborts a trickling upload with 408 once upload.max-duration passes")
    void abortsTricklingUploadAtTheDeadline() throws Exception {
        long total = 1024 * 1024;
        TestMultipart multipart = new TestMultipart()
                .metadata(TestContent.metadataJson("trickle.bin"))
                .file("trickle.bin", total, TestContent.DEFAULT_CHUNK);
        byte[] body = multipart.bytes();
        int prefixLength = 16 * 1024;

        RawHttp http = RawHttp.connect(port, Duration.ofSeconds(10));
        AtomicBoolean stop = new AtomicBoolean();
        Thread writer = new Thread(() -> {
            try {
                int position = prefixLength;
                while (!stop.get() && position < body.length) {
                    http.write(body, position, 1);
                    http.flush();
                    position++;
                    Thread.sleep(50);
                }
            } catch (IOException | InterruptedException e) {
                // The server closed the connection once the deadline tripped.
            }
        }, "trickle-writer");
        try {
            http.sendPostHeaders("/api/upload", multipart.contentTypeHeader(), multipart.length());
            http.write(body, 0, prefixLength);
            http.flush();
            writer.start();

            RawHttp.Response response = http.readResponse();

            stop.set(true);
            writer.join(2000);
            assertThat(response.status()).isEqualTo(HttpStatus.REQUEST_TIMEOUT.value());
            assertThat(response.bodyText()).contains("timed out");
        } finally {
            stop.set(true);
            http.close();
            writer.join(2000);
        }

        Await.awaitEmptyDirectory(storageRoot, Duration.ofSeconds(10));
        assertThat(TempDirs.listFiles(storageRoot)).isEmpty();
        TestMultipart small = smallMultipart();
        assertThat(TestHttp.postBytes(port, "/api/upload", small.contentTypeHeader(), small.bytes())
                .statusCode())
                .as("the upload permit is released after the timed-out transfer")
                .isEqualTo(HttpStatus.CREATED.value());
    }

    @Test
    @DisplayName("ends a stalled client at the Tomcat upload stall timeout and frees the permit")
    void abortsStalledClientAtTheStallTimeout() throws Exception {
        long total = 1024 * 1024;
        TestMultipart multipart = new TestMultipart()
                .metadata(TestContent.metadataJson("stalled.bin"))
                .file("stalled.bin", total, TestContent.DEFAULT_CHUNK);
        byte[] body = multipart.bytes();

        RawHttp http = RawHttp.connect(port, Duration.ofSeconds(5));
        try {
            http.sendPostHeaders("/api/upload", multipart.contentTypeHeader(), multipart.length());
            http.write(body, 0, 16 * 1024);
            http.flush();
            // The server is now inside the transfer, holding the permit and writing a .part file.
            Await.awaitPartialFile(storageRoot, Duration.ofSeconds(5));

            long started = System.nanoTime();
            try {
                RawHttp.Response response = http.readResponse();
                assertThat(response.status()).isBetween(400, 499);
            } catch (SocketTimeoutException e) {
                throw new AssertionError(
                        "Server did not abort the stalled upload within the stall timeout", e);
            } catch (IOException e) {
                // Tomcat may close the connection without an error response after a read timeout.
            }
            long elapsedMillis = (System.nanoTime() - started) / 1_000_000;
            assertThat(elapsedMillis)
                    .as("a stalled upload must not hold a worker thread past the stall timeout")
                    .isLessThan(5000);
        } finally {
            http.close();
        }

        Await.awaitEmptyDirectory(storageRoot, Duration.ofSeconds(10));
        assertThat(TempDirs.listFiles(storageRoot)).isEmpty();
        TestMultipart small = smallMultipart();
        HttpResponse<String> accepted = TestHttp.postBytes(port, "/api/upload",
                small.contentTypeHeader(), small.bytes());
        assertThat(accepted.statusCode())
                .as("the upload permit is released after the stalled transfer")
                .isEqualTo(HttpStatus.CREATED.value());
    }

    private static TestMultipart smallMultipart() {
        return new TestMultipart()
                .metadata(TestContent.metadataJson("small.bin"))
                .file("small.bin", TestContent.chunkBytes(4096, 0));
    }
}
