package dev.denis.hugeupload.error;

/**
 * The upload took longer than {@code upload.max-duration} to arrive. Thrown between reads once the
 * deadline has passed; a completely stalled connection is ended by Tomcat's upload stall timeout
 * ({@code upload.read-stall-timeout}) instead.
 */
public class UploadTimedOutException extends RuntimeException {

    public UploadTimedOutException(String message) {
        super(message);
    }
}
