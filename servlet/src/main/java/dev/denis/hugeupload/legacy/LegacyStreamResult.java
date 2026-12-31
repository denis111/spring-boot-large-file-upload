package dev.denis.hugeupload.legacy;

/**
 * What the naive "just use {@code request.getInputStream()}" endpoint observed: how many bytes were
 * still readable from the request stream in the handler, and how many bytes the container had
 * already parsed into the {@code file} part.
 *
 * @param streamedBytes bytes read from {@code request.getInputStream()} inside the handler
 * @param partBytes     size of the {@code file} part the servlet container already buffered
 */
public record LegacyStreamResult(long streamedBytes, long partBytes) {
}
