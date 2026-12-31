package dev.denis.hugeupload.api;

import dev.denis.hugeupload.support.TempDirs;
import dev.denis.hugeupload.support.TestContent;
import dev.denis.hugeupload.support.TestHttp;
import dev.denis.hugeupload.support.TestMultipart;
import jakarta.servlet.http.HttpServletRequest;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpStatus;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.web.multipart.MultipartException;
import org.springframework.web.multipart.MultipartHttpServletRequest;
import org.springframework.web.multipart.MultipartResolver;
import org.springframework.web.multipart.support.StandardServletMultipartResolver;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Proves the resolver bypass, rather than asserting it: Spring's multipart limits are set to 1KB
 * for a file and 4KB for a request, and a counting multipart resolver is installed in place of the
 * standard one.
 *
 * <p>A 4MB upload to {@code POST /api/upload} must succeed with the resolver never being called and
 * nothing spooled. The same resolver must still be invoked for a Spring MVC controller (the legacy
 * demonstration), proving it is live and it is the routing — not a disabled feature — that keeps it
 * away from the upload.
 */
@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
                "spring.servlet.multipart.max-file-size=1KB",
                "spring.servlet.multipart.max-request-size=4KB"
        })
@Import(ResolverBypassTest.CountingMultipartResolverConfig.class)
class ResolverBypassTest {

    static Path storageRoot;
    static Path spoolDirectory;

    @LocalServerPort
    int port;

    @Autowired
    AtomicInteger multipartResolverCalls;

    private final JsonMapper jsonMapper = new JsonMapper();

    @DynamicPropertySource
    static void registerProperties(DynamicPropertyRegistry registry) throws IOException {
        storageRoot = Files.createTempDirectory("huge-upload-servlet-bypass");
        spoolDirectory = Files.createTempDirectory("huge-upload-servlet-bypass-spool");
        registry.add("upload.storage-root", storageRoot::toString);
        registry.add("spring.servlet.multipart.location", spoolDirectory::toString);
    }

    @BeforeEach
    void resetCounter() {
        multipartResolverCalls.set(0);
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
    @DisplayName("a 4MB upload bypasses a 1KB multipart limit, the resolver and the spool directory")
    void streamingUploadBypassesTheResolver() throws Exception {
        long size = 4L * 1024 * 1024;
        TestMultipart multipart = new TestMultipart()
                .metadata(TestContent.metadataJson("bypass.bin"))
                .file("bypass.bin", size, TestContent.DEFAULT_CHUNK);

        HttpResponse<String> response = TestHttp.postMultipart(port, "/api/upload", multipart);

        assertThat(response.statusCode()).isEqualTo(HttpStatus.CREATED.value());
        UploadResult result = jsonMapper.readValue(response.body(), UploadResult.class);
        assertThat(result.size()).isEqualTo(size);
        assertThat(result.sha256())
                .isEqualTo(TestContent.sha256Hex(size, TestContent.DEFAULT_CHUNK));
        assertThat(multipartResolverCalls.get())
                .as("DispatcherServlet's multipart resolver must never see /api/upload")
                .isZero();
        assertThat(TempDirs.listFiles(spoolDirectory))
                .as("nothing is spooled to the multipart temp directory")
                .isEmpty();

        // The resolver is alive and in use for ordinary Spring MVC controllers: a tiny legacy
        // request (under both 1KB/4KB limits) goes through it.
        TestMultipart tiny = new TestMultipart()
                .metadata(TestContent.metadataJson("tiny.bin"))
                .file("tiny.bin", new byte[256]);
        HttpResponse<String> legacy = TestHttp.postBytes(port, "/api/legacy/input-stream",
                tiny.contentTypeHeader(), tiny.bytes());
        assertThat(legacy.statusCode()).isEqualTo(HttpStatus.OK.value());
        assertThat(multipartResolverCalls.get())
                .as("the same resolver is still installed for Spring MVC paths")
                .isGreaterThan(0);

        // And Spring's 1KB file limit is active for that legacy endpoint on the same server: 3KB
        // (under the 4KB request limit) is rejected during resolution.
        TestMultipart overLimit = new TestMultipart()
                .metadata(TestContent.metadataJson("over-limit.bin"))
                .file("over-limit.bin", TestContent.chunkBytes(3 * 1024, 0));
        HttpResponse<String> rejected = TestHttp.postBytes(port, "/api/legacy/multipart-file",
                overLimit.contentTypeHeader(), overLimit.bytes());
        assertThat(rejected.statusCode())
                .as("the same 1KB multipart limit still applies to Spring MVC paths")
                .isEqualTo(HttpStatus.CONTENT_TOO_LARGE.value());
    }

    @TestConfiguration(proxyBeanMethods = false)
    static class CountingMultipartResolverConfig {

        @Bean
        AtomicInteger multipartResolverCalls() {
            return new AtomicInteger();
        }

        @Bean(name = "multipartResolver")
        MultipartResolver countingMultipartResolver(AtomicInteger multipartResolverCalls) {
            StandardServletMultipartResolver delegate = new StandardServletMultipartResolver();
            return new MultipartResolver() {
                @Override
                public boolean isMultipart(HttpServletRequest request) {
                    multipartResolverCalls.incrementAndGet();
                    return delegate.isMultipart(request);
                }

                @Override
                public MultipartHttpServletRequest resolveMultipart(HttpServletRequest request)
                        throws MultipartException {
                    multipartResolverCalls.incrementAndGet();
                    return delegate.resolveMultipart(request);
                }

                @Override
                public void cleanupMultipart(MultipartHttpServletRequest request) {
                    delegate.cleanupMultipart(request);
                }
            };
        }
    }
}
