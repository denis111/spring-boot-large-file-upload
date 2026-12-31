package dev.denis.hugeupload.config;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.util.unit.DataSize;

import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class UploadPropertiesTest {

    private static final Duration MAX_DURATION = Duration.ofHours(2);
    private static final Duration STALL_TIMEOUT = Duration.ofSeconds(30);

    private static UploadProperties properties(String storageRoot, DataSize maxBytes,
                                               DataSize maxMetadataBytes, DataSize readBufferSize,
                                               int maxConcurrentUploads, int maxParts,
                                               Duration maxDuration, Duration readStallTimeout) {
        return new UploadProperties(storageRoot, maxBytes, maxMetadataBytes, readBufferSize,
                maxConcurrentUploads, maxParts, maxDuration, readStallTimeout, true);
    }

    private static UploadProperties valid(DataSize readBufferSize, int maxConcurrentUploads) {
        return properties("target/test-storage", DataSize.ofGigabytes(5), DataSize.ofKilobytes(64),
                readBufferSize, maxConcurrentUploads, 8, MAX_DURATION, STALL_TIMEOUT);
    }

    private static UploadProperties validWithPartsAndTimeouts(int maxParts, Duration maxDuration,
                                                              Duration readStallTimeout) {
        return properties("target/test-storage", DataSize.ofGigabytes(5), DataSize.ofKilobytes(64),
                DataSize.ofKilobytes(64), 8, maxParts, maxDuration, readStallTimeout);
    }

    @Test
    @DisplayName("accepts valid defaults and exposes them")
    void acceptsValidValues() {
        UploadProperties properties = valid(DataSize.ofKilobytes(64), 8);

        assertThat(properties.maxBytes().toBytes()).isEqualTo(5L * 1024 * 1024 * 1024);
        assertThat(properties.readBufferSize().toBytes()).isEqualTo(64 * 1024);
        assertThat(properties.maxConcurrentUploads()).isEqualTo(8);
        assertThat(properties.maxParts()).isEqualTo(8);
        assertThat(properties.maxDuration()).isEqualTo(MAX_DURATION);
        assertThat(properties.readStallTimeout()).isEqualTo(STALL_TIMEOUT);
        assertThat(properties.legacyEndpointsEnabled()).isTrue();
    }

    @Test
    @DisplayName("rejects non-positive read buffer sizes")
    void rejectsNonPositiveReadBufferSize() {
        assertThatThrownBy(() -> valid(DataSize.ofBytes(0), 8))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("upload.read-buffer-size");

        assertThatThrownBy(() -> valid(DataSize.ofBytes(-1), 8))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("upload.read-buffer-size");
    }

    @Test
    @DisplayName("rejects read buffer sizes above the 16MB ceiling")
    void rejectsOversizedReadBufferSize() {
        long max = UploadProperties.MAX_READ_BUFFER_SIZE_BYTES;
        DataSize atLimit = DataSize.ofBytes(max);
        assertThat(valid(atLimit, 8).readBufferSize().toBytes()).isEqualTo(max);

        assertThatThrownBy(() -> valid(DataSize.ofBytes(max + 1), 8))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("upload.read-buffer-size");
    }

    @Test
    @DisplayName("rejects a concurrency limit below one")
    void rejectsNonPositiveConcurrency() {
        assertThatThrownBy(() -> valid(DataSize.ofKilobytes(64), 0))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("upload.max-concurrent-uploads");
    }

    @Test
    @DisplayName("rejects non-positive size limits and a blank storage root")
    void rejectsInvalidLimitsAndStorageRoot() {
        assertThatThrownBy(() -> properties("target/test-storage", DataSize.ofBytes(0),
                DataSize.ofKilobytes(64), DataSize.ofKilobytes(64), 8, 8, MAX_DURATION, STALL_TIMEOUT))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("upload.max-bytes");

        assertThatThrownBy(() -> properties("target/test-storage", DataSize.ofGigabytes(5),
                DataSize.ofBytes(0), DataSize.ofKilobytes(64), 8, 8, MAX_DURATION, STALL_TIMEOUT))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("upload.max-metadata-bytes");

        assertThatThrownBy(() -> properties("  ", DataSize.ofGigabytes(5),
                DataSize.ofKilobytes(64), DataSize.ofKilobytes(64), 8, 8, MAX_DURATION, STALL_TIMEOUT))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("upload.storage-root");
    }

    @Test
    @DisplayName("rejects a part limit below one")
    void rejectsNonPositiveMaxParts() {
        assertThatThrownBy(() -> validWithPartsAndTimeouts(0, MAX_DURATION, STALL_TIMEOUT))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("upload.max-parts");
    }

    @Test
    @DisplayName("rejects non-positive deadlines and stall timeouts")
    void rejectsNonPositiveDurations() {
        assertThatThrownBy(() -> validWithPartsAndTimeouts(8, Duration.ZERO, STALL_TIMEOUT))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("upload.max-duration");
        assertThatThrownBy(() -> validWithPartsAndTimeouts(8, MAX_DURATION, Duration.ofSeconds(-1)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("upload.read-stall-timeout");
    }

    @Test
    @DisplayName("rejects a stall timeout that does not fit Tomcat's millisecond int")
    void rejectsHugeStallTimeout() {
        assertThatThrownBy(() -> validWithPartsAndTimeouts(8, MAX_DURATION,
                Duration.ofMillis(Integer.MAX_VALUE + 1L)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("upload.read-stall-timeout");
        assertThatThrownBy(() -> validWithPartsAndTimeouts(8, MAX_DURATION, Duration.ofNanos(500_000)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("upload.read-stall-timeout");
    }
}
