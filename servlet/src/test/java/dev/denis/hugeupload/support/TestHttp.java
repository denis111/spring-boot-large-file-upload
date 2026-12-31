package dev.denis.hugeupload.support;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;

/**
 * Small JDK {@link HttpClient} wrapper for the API tests: returns the response whatever its status
 * and sends multipart bodies as chunked streams without buffering them in the test JVM.
 */
public final class TestHttp {

    private static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(10);
    private static final Duration DEFAULT_TIMEOUT = Duration.ofSeconds(60);
    private static final HttpClient CLIENT = HttpClient.newBuilder()
            .version(HttpClient.Version.HTTP_1_1)
            .connectTimeout(CONNECT_TIMEOUT)
            .build();

    private TestHttp() {
    }

    public static URI uri(int port, String path) {
        return URI.create("http://localhost:" + port + path);
    }

    /** POSTs a multipart body as a chunked stream (no Content-Length). */
    public static HttpResponse<String> postMultipart(int port, String path, TestMultipart multipart)
            throws IOException, InterruptedException {
        return postMultipart(port, path, multipart, DEFAULT_TIMEOUT);
    }

    public static HttpResponse<String> postMultipart(int port, String path, TestMultipart multipart,
                                                     Duration timeout)
            throws IOException, InterruptedException {
        HttpRequest request = HttpRequest.newBuilder(uri(port, path))
                .timeout(timeout)
                .header("Content-Type", multipart.contentTypeHeader())
                .POST(HttpRequest.BodyPublishers.ofInputStream(multipart::stream))
                .build();
        return CLIENT.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
    }

    /** POSTs a fully materialised byte array with the given Content-Type. */
    public static HttpResponse<String> postBytes(int port, String path, String contentType, byte[] body)
            throws IOException, InterruptedException {
        HttpRequest.Builder builder = HttpRequest.newBuilder(uri(port, path))
                .timeout(DEFAULT_TIMEOUT)
                .POST(HttpRequest.BodyPublishers.ofByteArray(body));
        if (contentType != null) {
            builder.header("Content-Type", contentType);
        }
        return CLIENT.send(builder.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
    }

    public static HttpResponse<String> get(int port, String path) throws IOException, InterruptedException {
        HttpRequest request = HttpRequest.newBuilder(uri(port, path))
                .timeout(DEFAULT_TIMEOUT)
                .GET()
                .build();
        return CLIENT.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
    }
}
