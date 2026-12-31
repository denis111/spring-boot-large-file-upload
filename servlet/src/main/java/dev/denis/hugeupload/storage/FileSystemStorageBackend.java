package dev.denis.hugeupload.storage;

import dev.denis.hugeupload.config.UploadProperties;
import dev.denis.hugeupload.error.StorageException;
import dev.denis.hugeupload.error.UploadTooLargeException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.UUID;

/**
 * Streams an upload straight to the filesystem on the calling thread.
 *
 * <p>The whole file is never held anywhere: a fixed-size buffer is read from the request stream,
 * hashed, and written to disk in one pass. Memory per upload is bounded by the read buffer size
 * regardless of whether the upload is 5MB or 50GB. There is no framework demand signal here; the
 * backpressure is the blocking thread itself. A slow client parks the thread in {@code read()}; a
 * slow disk parks it in {@code write()}, and while it is parked it stops reading the socket, so TCP
 * flow control eventually slows the sender too.
 *
 * <p>Two details are easy to get wrong, and are the same obligations the WebFlux version has:
 * <ul>
 *   <li><strong>Partial files.</strong> Bytes already written stay on disk when the stream fails,
 *       so the {@code .part} file is deleted in a {@code finally} block for every failure path —
 *       including an {@link IOException} from the client disconnecting mid-transfer. The final file
 *       appears only by an atomic rename, so a half-written upload is never visible under the key a
 *       caller was given.</li>
 *   <li><strong>The size ceiling is enforced mid-stream.</strong> The check happens before the
 *       offending chunk is written, so an oversized upload is rejected early instead of after the
 *       whole file has been received. The trade-off is honest: when you abort mid-upload, the client
 *       may see the connection drop before the error body arrives.</li>
 * </ul>
 */
@Component
public class FileSystemStorageBackend implements StorageBackend {

    private static final Logger log = LoggerFactory.getLogger(FileSystemStorageBackend.class);
    private static final String PART_SUFFIX = ".part";

    private final Path root;
    private final long maxBytes;
    private final int bufferSize;

    public FileSystemStorageBackend(UploadProperties properties) {
        this.root = Path.of(properties.storageRoot());
        this.maxBytes = properties.maxBytes().toBytes();
        this.bufferSize = Math.toIntExact(properties.readBufferSize().toBytes());
    }

    @Override
    public StoredUpload store(InputStream content, StorageSpec spec) throws IOException {
        // The client's filename deliberately plays no part in this path: a hostile
        // "../../etc/passwd" cannot influence where anything is written.
        String key = spec.key() == null || spec.key().isBlank()
                ? UUID.randomUUID().toString()
                : spec.key();
        Path tempFile = root.resolve(key + PART_SUFFIX);
        Path targetFile = root.resolve(key);
        MessageDigest digest = sha256();
        long written = 0;
        boolean committed = false;
        OutputStream out = null;

        try {
            try {
                Files.createDirectories(root);
                out = Files.newOutputStream(tempFile,
                        StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE);
            } catch (IOException e) {
                throw new StorageException("Could not create upload file " + tempFile, e);
            }

            byte[] buffer = new byte[bufferSize];
            int read;
            while ((read = content.read(buffer)) != -1) {
                if (read == 0) {
                    continue;
                }
                long total = written + read;
                if (total > maxBytes) {
                    // Rejected before this chunk is written; the finally block removes the .part.
                    throw new UploadTooLargeException(maxBytes, total);
                }
                digest.update(buffer, 0, read);
                try {
                    out.write(buffer, 0, read);
                } catch (IOException e) {
                    throw new StorageException("Could not write upload to " + tempFile, e);
                }
                written = total;
            }

            try {
                out.close();
            } catch (IOException e) {
                throw new StorageException("Could not finish writing upload " + tempFile, e);
            }
            out = null;

            try {
                moveIntoPlace(tempFile, targetFile);
            } catch (IOException e) {
                throw new StorageException("Could not commit upload " + targetFile, e);
            }
            committed = true;
        } finally {
            if (out != null) {
                try {
                    out.close();
                } catch (IOException e) {
                    log.debug("Could not close partial upload {}", tempFile, e);
                }
            }
            if (!committed) {
                deleteQuietly(tempFile);
            }
        }

        StoredUpload stored = new StoredUpload(targetFile.getFileName().toString(), written,
                HexFormat.of().formatHex(digest.digest()));
        log.info("Stored {} ({} bytes, sha256={})", stored.key(), stored.size(), stored.sha256());
        return stored;
    }

    @Override
    public void delete(String key) {
        try {
            Files.deleteIfExists(root.resolve(key));
        } catch (IOException e) {
            throw new StorageException("Could not delete stored object " + key, e);
        }
    }

    /**
     * Publishes the finished file under its final name.
     *
     * <p>The {@code .part} suffix plus an atomic move means a half-written upload is never visible
     * under the key a caller was given — the same property S3 multipart gets from completing an
     * upload rather than writing bytes to the destination directly.
     *
     * <p>Order matters on Windows: you cannot move a file that is still open, which is why the
     * stream is closed before the rename.
     */
    private static void moveIntoPlace(Path tempFile, Path targetFile) throws IOException {
        try {
            Files.move(tempFile, targetFile, StandardCopyOption.ATOMIC_MOVE);
        } catch (AtomicMoveNotSupportedException e) {
            // Some filesystems cannot promise atomicity; a same-directory rename is still the best
            // available option.
            log.debug("Atomic move unsupported, falling back to a plain move", e);
            Files.move(tempFile, targetFile, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    private static void deleteQuietly(Path path) {
        try {
            Files.deleteIfExists(path);
        } catch (Exception e) {
            log.warn("Could not remove partial upload {}", path, e);
        }
    }

    private static MessageDigest sha256() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is required by the platform", e);
        }
    }
}
