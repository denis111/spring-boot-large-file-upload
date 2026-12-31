package dev.denis.hugeupload.service;

import dev.denis.hugeupload.config.UploadProperties;
import org.springframework.stereotype.Component;

import java.util.concurrent.Semaphore;

/**
 * Caps how many uploads may be in flight at once, and rejects the rest immediately.
 *
 * <p>On the servlet stack a blocking transfer holds one container worker thread for its whole
 * duration — parked in {@code read()} while waiting for a slow client, parked in {@code write()}
 * while waiting for slow storage. Without a cap, enough slow uploads would occupy every thread in
 * Tomcat's pool and starve the rest of the application.
 *
 * <p>The policy here is <strong>reject, don't queue</strong>: a request that cannot get a permit is
 * answered with 503 and {@code Retry-After} straight away, without reading a byte of its body. That
 * keeps the queue inside Tomcat's bounded accept backlog (see {@code server.tomcat.accept-count})
 * rather than inside the application, and gives the caller an explicit signal to back off. The
 * trade-off versus queueing is that a client is told "no" without waiting; for large uploads, where
 * a queued request could easily time out anyway, failing fast is usually the kinder behaviour.
 *
 * <p>Note that one slot is held for the full transfer, including however long a slow client takes
 * to send its bytes and however long storage takes to write them. The permit is released when the
 * upload finishes, fails, or the client goes away.
 */
@Component
public class UploadConcurrencyGate {

    private final Semaphore permits;
    private final int maxConcurrentUploads;

    public UploadConcurrencyGate(UploadProperties properties) {
        this.maxConcurrentUploads = properties.maxConcurrentUploads();
        this.permits = new Semaphore(maxConcurrentUploads);
    }

    /** Non-blocking: returns {@code false} immediately when every upload slot is busy. */
    public boolean tryAcquire() {
        return permits.tryAcquire();
    }

    /** Gives a slot back; must be called exactly once for every successful {@link #tryAcquire()}. */
    public void release() {
        permits.release();
    }

    public int maxConcurrentUploads() {
        return maxConcurrentUploads;
    }
}
