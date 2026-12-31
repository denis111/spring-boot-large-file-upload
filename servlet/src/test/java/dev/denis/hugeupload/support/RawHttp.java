package dev.denis.hugeupload.support;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;

/**
 * A raw HTTP/1.1 client over a socket, for tests that need control an HTTP client library hides:
 * pausing mid-body until the server has written bytes, aborting the connection abruptly, or holding
 * one upload open while another is attempted.
 */
public final class RawHttp implements AutoCloseable {

    public record Response(int status, Map<String, String> headers, byte[] body) {
        public String bodyText() {
            return new String(body, StandardCharsets.UTF_8);
        }

        public String header(String name) {
            return headers.get(name.toLowerCase(Locale.ROOT));
        }
    }

    private final Socket socket;
    private final InputStream in;
    private final OutputStream out;

    private RawHttp(Socket socket) throws IOException {
        this.socket = socket;
        this.in = new BufferedInputStream(socket.getInputStream());
        this.out = new BufferedOutputStream(socket.getOutputStream());
    }

    public static RawHttp connect(int port) throws IOException {
        return connect(port, Duration.ofSeconds(60));
    }

    public static RawHttp connect(int port, Duration readTimeout) throws IOException {
        Socket socket = new Socket();
        socket.connect(new InetSocketAddress("localhost", port), 5000);
        socket.setSoTimeout(Math.toIntExact(readTimeout.toMillis()));
        return new RawHttp(socket);
    }

    public void sendPostHeaders(String path, String contentType, long contentLength) throws IOException {
        String headers = "POST " + path + " HTTP/1.1\r\n"
                + "Host: localhost\r\n"
                + "Content-Type: " + contentType + "\r\n"
                + "Content-Length: " + contentLength + "\r\n"
                + "Connection: close\r\n"
                + "\r\n";
        out.write(headers.getBytes(StandardCharsets.US_ASCII));
        out.flush();
    }

    public void write(byte[] data) throws IOException {
        out.write(data);
    }

    public void write(byte[] data, int offset, int length) throws IOException {
        out.write(data, offset, length);
    }

    /** Streams every byte of {@code data} to the socket without materialising it again. */
    public void writeStream(InputStream data) throws IOException {
        byte[] buffer = new byte[64 * 1024];
        int read;
        while ((read = data.read(buffer)) != -1) {
            out.write(buffer, 0, read);
        }
        out.flush();
    }

    public void flush() throws IOException {
        out.flush();
    }

    public Response readResponse() throws IOException {
        String statusLine = readLine();
        if (statusLine == null || statusLine.isEmpty()) {
            throw new IOException("Server closed the connection without a response");
        }
        String[] parts = statusLine.split(" ");
        int status = Integer.parseInt(parts[1]);
        Map<String, String> headers = new LinkedHashMap<>();
        String line;
        while ((line = readLine()) != null && !line.isEmpty()) {
            int colon = line.indexOf(':');
            if (colon > 0) {
                headers.put(line.substring(0, colon).trim().toLowerCase(Locale.ROOT),
                        line.substring(colon + 1).trim());
            }
        }
        byte[] body;
        String contentLength = headers.get("content-length");
        if (contentLength != null) {
            body = in.readNBytes(Integer.parseInt(contentLength));
        } else {
            body = in.readAllBytes();
        }
        return new Response(status, headers, body);
    }

    private String readLine() throws IOException {
        ByteArrayOutputStream line = new ByteArrayOutputStream();
        int b;
        while ((b = in.read()) != -1) {
            if (b == '\n') {
                break;
            }
            if (b != '\r') {
                line.write(b);
            }
        }
        if (b == -1 && line.size() == 0) {
            return null;
        }
        return line.toString(StandardCharsets.ISO_8859_1);
    }

    /** Closes abruptly with a TCP reset, as a client that crashes or loses its network would. */
    public void abort() {
        try {
            socket.setSoLinger(true, 0);
        } catch (Exception ignored) {
            // Best effort: a normal close still ends the request.
        }
        try {
            socket.close();
        } catch (IOException ignored) {
            // Nothing more to do.
        }
    }

    @Override
    public void close() {
        try {
            socket.close();
        } catch (IOException ignored) {
            // Nothing more to do.
        }
    }
}
