package dev.denis.hugeupload.streaming;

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
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * A client that disappears mid-upload must not leave a {@code .part} file behind.
 *
 * <p>On the servlet stack the server learns about the disconnect as an {@code IOException} from
 * {@code request.getInputStream()} or a premature end of stream. The storage backend deletes the
 * partial file on every failure path; this test pins that with a real TCP reset.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class ClientDisconnectTest {

    private static final Duration FILE_WAIT = Duration.ofSeconds(30);
    private static final Duration CLEANUP_WAIT = Duration.ofSeconds(10);

    static Path storageRoot;

    @LocalServerPort
    int port;

    @DynamicPropertySource
    static void registerProperties(DynamicPropertyRegistry registry) throws IOException {
        storageRoot = Files.createTempDirectory("huge-upload-servlet-disconnect");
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
    @DisplayName("deletes the partial file when the client resets the connection mid-upload")
    void deletesPartialFileOnClientDisconnect() throws Exception {
        long total = 4L * 1024 * 1024;
        TestMultipart multipart = new TestMultipart()
                .metadata(TestContent.metadataJson("aborted.bin"))
                .file("aborted.bin", total, TestContent.DEFAULT_CHUNK);
        byte[] body = multipart.bytes();

        RawHttp http = RawHttp.connect(port);
        try {
            http.sendPostHeaders("/api/upload", multipart.contentTypeHeader(), multipart.length());
            http.write(body, 0, 1024 * 1024);
            http.flush();

            long onDisk = Await.awaitPartialFile(storageRoot, FILE_WAIT);
            assertThat(onDisk).isGreaterThan(0);

            http.abort();
        } finally {
            http.close();
        }

        Await.awaitEmptyDirectory(storageRoot, CLEANUP_WAIT);
        assertThat(TempDirs.listFiles(storageRoot))
                .as("no final file and no leftover .part after the client vanished")
                .isEmpty();
    }
}
