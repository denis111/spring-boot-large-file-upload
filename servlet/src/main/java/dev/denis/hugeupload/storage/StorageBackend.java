package dev.denis.hugeupload.storage;

import java.io.IOException;
import java.io.InputStream;

/**
 * Where uploaded bytes end up.
 *
 * <p>The contract is blocking and end-to-end streaming: bytes are read from {@code content} at the
 * natural pace of the caller's thread and written as they arrive. Nothing in this interface requires
 * the whole object in memory, which is what makes a 10GB upload and a 10MB upload cost the same
 * heap.
 *
 * <p>This is also the seam the paid pipeline plugs into: an S3 backend implements this interface by
 * feeding an {@code InputStream} to the SDK's multipart upload (or streaming part by part), and the
 * rest of the application is unchanged.
 */
public interface StorageBackend {

    /**
     * Reads {@code content} to its end, writes it to storage, and returns what was stored.
     *
     * <p>Implementations must leave no partial object behind if the read fails (including when the
     * client disconnects), if the size limit is exceeded, or if storage fails. The final object must
     * only become visible once complete.
     *
     * @throws IOException if reading {@code content} fails (for a request body, a client disconnect)
     * @throws dev.denis.hugeupload.error.UploadTooLargeException if the configured ceiling is exceeded
     * @throws dev.denis.hugeupload.error.StorageException if writing or committing fails
     */
    StoredUpload store(InputStream content, StorageSpec spec) throws IOException;

    /** Removes a previously stored object; used for rollback. */
    void delete(String key);
}
