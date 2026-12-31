package dev.denis.hugeupload.support;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Objects;

/**
 * Generates test payloads of any size without writing them to disk or holding them in memory — the
 * same trick the application under test has to perform, applied to its own tests.
 *
 * <p>Content is deterministic: byte {@code i} is {@code (byte) (i * 31)}, so the expected SHA-256
 * can be computed by running the identical generator locally.
 */
public final class TestContent {

    public static final int DEFAULT_CHUNK = 64 * 1024;

    private TestContent() {
    }

    /** The bytes of one block of content starting at {@code offset}. */
    public static byte[] chunkBytes(int size, long offset) {
        byte[] bytes = new byte[size];
        for (int i = 0; i < size; i++) {
            bytes[i] = (byte) ((offset + i) * 31);
        }
        return bytes;
    }

    /** SHA-256 of the bytes {@link #chunkBytes} produces for {@code totalBytes} in chunks. */
    public static String sha256Hex(long totalBytes, int chunkSize) {
        MessageDigest digest;
        try {
            digest = MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
        long offset = 0;
        while (offset < totalBytes) {
            int size = (int) Math.min(chunkSize, totalBytes - offset);
            digest.update(chunkBytes(size, offset));
            offset += size;
        }
        return HexFormat.of().formatHex(digest.digest());
    }

    public static String metadataJson(String filename) {
        return "{\"filename\":\"" + filename + "\",\"contentType\":\"application/octet-stream\"}";
    }

    /** SHA-256 of a file on disk, streamed rather than read into a byte array. */
    public static String sha256OfFile(Path path) throws IOException {
        MessageDigest digest;
        try {
            digest = MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
        try (InputStream in = Files.newInputStream(path)) {
            byte[] buffer = new byte[8192];
            int read;
            while ((read = in.read(buffer)) > 0) {
                digest.update(buffer, 0, read);
            }
        }
        return HexFormat.of().formatHex(digest.digest());
    }

    /**
     * Streams the deterministic content lazily, one chunk at a time. Nothing proportional to
     * {@code totalBytes} is held in memory, so a test can feed hundreds of megabytes from a small
     * heap.
     */
    public static final class GeneratedInputStream extends InputStream {

        private final long total;
        private final int chunkSize;
        private long position;
        private byte[] chunk = new byte[0];
        private int chunkPos;

        public GeneratedInputStream(long total, int chunkSize) {
            if (total < 0) {
                throw new IllegalArgumentException("total must not be negative");
            }
            if (chunkSize <= 0) {
                throw new IllegalArgumentException("chunkSize must be positive");
            }
            this.total = total;
            this.chunkSize = chunkSize;
        }

        @Override
        public int read() {
            byte[] one = new byte[1];
            int n = read(one, 0, 1);
            return n < 0 ? -1 : (one[0] & 0xFF);
        }

        @Override
        public int read(byte[] b, int off, int len) {
            Objects.checkFromIndexSize(off, len, b.length);
            if (len == 0) {
                return 0;
            }
            if (position >= total) {
                return -1;
            }
            if (chunkPos >= chunk.length) {
                int size = (int) Math.min(chunkSize, total - position);
                chunk = chunkBytes(size, position);
                chunkPos = 0;
            }
            int toCopy = (int) Math.min(len, Math.min(chunk.length - chunkPos, total - position));
            System.arraycopy(chunk, chunkPos, b, off, toCopy);
            chunkPos += toCopy;
            position += toCopy;
            return toCopy;
        }
    }
}
