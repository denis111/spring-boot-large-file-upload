package dev.denis.hugeupload.support;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.OptionalLong;
import java.util.concurrent.locks.LockSupport;
import java.util.stream.Stream;

/**
 * Polls the filesystem for evidence that the server is writing (or has cleaned up) as expected, so
 * tests do not depend on sleeps or on fixed timing.
 */
public final class Await {

    private static final Duration POLL = Duration.ofMillis(20);

    private Await() {
    }

    /** Waits until a non-empty {@code *.part} file exists under {@code storageRoot}. */
    public static long awaitPartialFile(Path storageRoot, Duration timeout) {
        long deadline = System.nanoTime() + timeout.toNanos();
        while (System.nanoTime() < deadline) {
            try (Stream<Path> files = Files.list(storageRoot)) {
                OptionalLong largest = files
                        .filter(path -> path.getFileName().toString().endsWith(".part"))
                        .mapToLong(Await::sizeOrZero)
                        .max();
                if (largest.isPresent() && largest.getAsLong() > 0) {
                    return largest.getAsLong();
                }
            } catch (IOException e) {
                // The directory may not exist yet; keep polling.
            }
            LockSupport.parkNanos(POLL.toNanos());
        }
        throw new AssertionError("No non-empty .part file appeared in " + storageRoot
                + " within " + timeout.toSeconds() + "s (files: " + TempDirs.listFiles(storageRoot) + ")");
    }

    /** Waits until a non-empty regular file (any name) exists in {@code directory}. */
    public static Path awaitAnyNonEmptyFile(Path directory, Duration timeout) {
        long deadline = System.nanoTime() + timeout.toNanos();
        while (System.nanoTime() < deadline) {
            for (Path path : TempDirs.listFiles(directory)) {
                if (Files.isRegularFile(path) && sizeOrZero(path) > 0) {
                    return path;
                }
            }
            LockSupport.parkNanos(POLL.toNanos());
        }
        throw new AssertionError("No non-empty file appeared in " + directory
                + " within " + timeout.toSeconds() + "s (files: " + TempDirs.listFiles(directory) + ")");
    }

    /** Waits until {@code directory} exists and has no entries. */
    public static void awaitEmptyDirectory(Path directory, Duration timeout) {
        long deadline = System.nanoTime() + timeout.toNanos();
        while (System.nanoTime() < deadline) {
            if (TempDirs.listFiles(directory).isEmpty()) {
                return;
            }
            LockSupport.parkNanos(POLL.toNanos());
        }
        throw new AssertionError("Directory " + directory + " still contains "
                + TempDirs.listFiles(directory) + " after " + timeout.toSeconds() + "s");
    }

    private static long sizeOrZero(Path path) {
        try {
            return Files.size(path);
        } catch (IOException e) {
            return 0L;
        }
    }
}
