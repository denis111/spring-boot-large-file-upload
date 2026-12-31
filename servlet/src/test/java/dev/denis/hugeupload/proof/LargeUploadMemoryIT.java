package dev.denis.hugeupload.proof;

import dev.denis.hugeupload.api.UploadResult;
import dev.denis.hugeupload.support.AppProcess;
import dev.denis.hugeupload.support.RawHttp;
import dev.denis.hugeupload.support.TempDirs;
import dev.denis.hugeupload.support.TestContent;
import dev.denis.hugeupload.support.TestMultipart;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.http.HttpStatus;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The headline result, measured rather than asserted: a file several times larger than the heap.
 *
 * <p>The application runs as a separate process with a hard {@code -Xmx}, because the point of the
 * exercise is what happens to <em>its</em> heap. Each test uploads a payload generated on the fly,
 * so nothing on the test side needs the space either.
 *
 * <p>Opt-in, since it moves half a gigabyte:
 * <pre>./mvnw verify -DskipITs=false
 * ./mvnw verify -DskipITs=false -Dupload.proof.size=2GB</pre>
 */
class LargeUploadMemoryIT {

    /** Small enough to run by default, large enough that buffering it is fatal at the given heap. */
    private static final long DEFAULT_SIZE = 512L * 1024 * 1024;
    private static final String HEAP = "256m";
    private static final int CHUNK = 64 * 1024;

    @TempDir
    Path tempDirectory;

    private AppProcess startApp(Path storageRoot, Path spoolDirectory, List<String> appArgs)
            throws IOException {
        List<String> args = new ArrayList<>(List.of(
                "--upload.storage-root=" + storageRoot,
                "--spring.servlet.multipart.location=" + spoolDirectory));
        args.addAll(appArgs);
        return AppProcess.start(HEAP, List.of(), args);
    }

    private static long payloadSize() {
        String configured = System.getProperty("upload.proof.size", "");
        if (configured.isBlank()) {
            return DEFAULT_SIZE;
        }
        String value = configured.trim().toUpperCase();
        long multiplier = 1;
        if (value.endsWith("GB")) {
            multiplier = 1024L * 1024 * 1024;
            value = value.substring(0, value.length() - 2);
        } else if (value.endsWith("MB")) {
            multiplier = 1024L * 1024;
            value = value.substring(0, value.length() - 2);
        }
        return Long.parseLong(value.trim()) * multiplier;
    }

    @Test
    @DisplayName("streams a payload larger than the heap to disk, byte for byte")
    void streamsPayloadLargerThanTheHeap() throws Exception {
        long size = payloadSize();
        String expectedDigest = TestContent.sha256Hex(size, CHUNK);
        Path storageRoot = Files.createDirectories(tempDirectory.resolve("streaming-storage"));
        Path spoolDirectory = Files.createDirectories(tempDirectory.resolve("streaming-spool"));

        try (AppProcess app = startApp(storageRoot, spoolDirectory, List.of())) {
            TestMultipart multipart = new TestMultipart()
                    .metadata(TestContent.metadataJson("huge.bin"))
                    .file("huge.bin", size, CHUNK);

            // A raw socket with a Content-Length streams the generated payload far faster than
            // java.net.http.HttpClient's chunked InputStream publisher, which is ~10x slower on
            // this size (the server is not the bottleneck: curl reaches ~45MB/s on the same box).
            RawHttp.Response response;
            try (RawHttp http = RawHttp.connect(app.port())) {
                http.sendPostHeaders("/api/upload", multipart.contentTypeHeader(),
                        multipart.length());
                http.writeStream(multipart.stream());
                response = http.readResponse();
            }

            assertThat(response.status())
                    .as("a %d byte upload through a %s heap", size, HEAP)
                    .isEqualTo(HttpStatus.CREATED.value());
            UploadResult result = new JsonMapper().readValue(response.bodyText(), UploadResult.class);
            assertThat(result.size()).isEqualTo(size);
            assertThat(result.sha256())
                    .as("every byte survived the trip")
                    .isEqualTo(expectedDigest);

            assertThat(app.isAlive()).as("the app should not have died").isTrue();
            assertThat(app.outputContains("OutOfMemoryError")).isFalse();

            Path stored = storageRoot.resolve(result.id());
            assertThat(stored).exists();
            assertThat(TestContent.sha256OfFile(stored)).isEqualTo(expectedDigest);
            assertThat(TempDirs.listFiles(storageRoot))
                    .as("only the committed file remains")
                    .containsExactly(stored);
        }
    }

    @Test
    @DisplayName("MultipartFile with an in-memory threshold dies on the same payload at the same heap")
    void multipartFileWithLargeThresholdCannotSurviveTheSamePayload() throws Exception {
        long size = payloadSize();
        Path storageRoot = Files.createDirectories(tempDirectory.resolve("legacy-storage"));
        Path spoolDirectory = Files.createDirectories(tempDirectory.resolve("legacy-spool"));

        // The conventional endpoint with an in-memory threshold above the payload: Spring hands the
        // part to Tomcat, which holds everything under the threshold in the heap before the handler
        // runs. Sizes are derived from the payload so -Dupload.proof.size=2GB still reaches the OOM
        // rather than tripping max-file-size first (1GB is enough for the default 512MB payload).
        long limitMegabytes = Math.max(1024, (size >> 20) + 256);
        List<String> legacyArgs = List.of(
                "--spring.servlet.multipart.max-file-size=" + limitMegabytes + "MB",
                "--spring.servlet.multipart.max-request-size=" + (limitMegabytes * 2) + "MB",
                "--spring.servlet.multipart.file-size-threshold=" + limitMegabytes + "MB");
        try (AppProcess app = startApp(storageRoot, spoolDirectory, legacyArgs)) {
            TestMultipart multipart = new TestMultipart()
                    .metadata(TestContent.metadataJson("huge.bin"))
                    .file("huge.bin", size, CHUNK);

            boolean succeeded;
            try (RawHttp http = RawHttp.connect(app.port())) {
                http.sendPostHeaders("/api/legacy/multipart-file", multipart.contentTypeHeader(),
                        multipart.length());
                http.writeStream(multipart.stream());
                RawHttp.Response response = http.readResponse();
                succeeded = response.status() >= 200 && response.status() < 300;
            } catch (IOException e) {
                // Expected: the connection dies when the server process runs out of heap.
                succeeded = false;
            }

            assertThat(succeeded)
                    .as("MultipartFile holds the whole payload in memory, so it cannot survive a %s heap",
                            HEAP)
                    .isFalse();

            long deadline = System.nanoTime() + Duration.ofSeconds(30).toNanos();
            while (app.isAlive() && System.nanoTime() < deadline) {
                Thread.sleep(100);
            }
            assertThat(app.isAlive())
                    .as("the JVM should exit after the out-of-memory")
                    .isFalse();
            // The output reader is a separate thread; give it a moment to drain the final line.
            long outputDeadline = System.nanoTime() + Duration.ofSeconds(10).toNanos();
            while (!app.outputContains("OutOfMemoryError") && System.nanoTime() < outputDeadline) {
                Thread.sleep(50);
            }
            assertThat(app.outputContains("OutOfMemoryError"))
                    .as("the failure should be an out-of-memory, not something else")
                    .isTrue();
            assertThat(TempDirs.listFiles(storageRoot)).isEmpty();
        }
    }
}
