package dev.denis.hugeupload.api;

import dev.denis.hugeupload.support.TestContent;
import dev.denis.hugeupload.support.TestHttp;
import dev.denis.hugeupload.support.TestMultipart;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.http.HttpStatus;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * A storage failure is our fault, not the caller's, and the 500 response must not disclose where
 * the server keeps its files.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class StorageFailureTest {

    static Path storageRootIsAFile;

    @LocalServerPort
    int port;

    @DynamicPropertySource
    static void registerProperties(DynamicPropertyRegistry registry) throws IOException {
        // Making the storage root a regular file makes Files.createDirectories fail and produces a
        // StorageException whose message includes the server-side path.
        storageRootIsAFile = Files.createTempFile("huge-upload-storage-is-a-file", ".tmp");
        registry.add("upload.storage-root", storageRootIsAFile::toString);
    }

    @AfterAll
    static void cleanUp() {
        try {
            Files.deleteIfExists(storageRootIsAFile);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    @Test
    @DisplayName("returns a generic 500 problem detail without the server-side storage path")
    void storageFailureDoesNotLeakServerPaths() throws Exception {
        TestMultipart multipart = new TestMultipart()
                .metadata(TestContent.metadataJson("broken.bin"))
                .file("broken.bin", TestContent.chunkBytes(4096, 0));

        HttpResponse<String> response = TestHttp.postMultipart(port, "/api/upload", multipart);

        assertThat(response.statusCode()).isEqualTo(HttpStatus.INTERNAL_SERVER_ERROR.value());
        assertThat(response.headers().firstValue("Content-Type").orElse(""))
                .startsWith("application/problem+json");
        assertThat(response.body())
                .contains("Storage failure")
                .doesNotContain(storageRootIsAFile.toString())
                .doesNotContain(storageRootIsAFile.getFileName().toString())
                .doesNotContain("Could not create upload file");
    }
}
