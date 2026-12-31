package dev.denis.hugeupload.legacy;

import dev.denis.hugeupload.api.UploadMetadata;
import dev.denis.hugeupload.api.UploadResult;
import dev.denis.hugeupload.service.UploadMetadataCodec;
import dev.denis.hugeupload.storage.StorageBackend;
import dev.denis.hugeupload.storage.StorageSpec;
import dev.denis.hugeupload.storage.StoredUpload;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.Part;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

import java.io.IOException;
import java.io.InputStream;
import java.util.UUID;

import static dev.denis.hugeupload.util.Filenames.sanitize;

/**
 * Demonstration endpoints. Every one of these is a way to lose.
 *
 * <p>They exist so the claims in the article are reproducible rather than asserted, and they are
 * disabled with {@code upload.legacy-endpoints-enabled=false}. <strong>Do not ship these.</strong>
 *
 * <p>Each endpoint isolates one failure:
 * <ol>
 *   <li>{@code /input-stream} — the snippet that says "drop {@code MultipartFile} and call
 *       {@code request.getInputStream()}". With {@code multipart/form-data} and Spring's multipart
 *       resolver enabled, the body has already been parsed and spooled before the handler runs, so
 *       the input stream is at end-of-stream and the handler reads zero bytes while the container
 *       holds the whole file in the {@code file} part.</li>
 *   <li>{@code /multipart-file} — the conventional {@code MultipartFile} endpoint. Convenient, and
 *       capped by {@code spring.servlet.multipart.max-file-size} (1MB by default in Spring Boot);
 *       the handler only runs once the entire body has been received and dumped to memory or a temp
 *       file.</li>
 * </ol>
 */
@RestController
@RequestMapping("/api/legacy")
@ConditionalOnProperty(name = "upload.legacy-endpoints-enabled", havingValue = "true", matchIfMissing = true)
public class LegacyUploadController {

    private final StorageBackend storage;
    private final UploadMetadataCodec metadataCodec;

    public LegacyUploadController(StorageBackend storage, UploadMetadataCodec metadataCodec) {
        this.storage = storage;
        this.metadataCodec = metadataCodec;
    }

    /**
     * The bad advice: a Spring MVC handler for {@code multipart/form-data} that reads
     * {@code request.getInputStream()} instead of a {@code MultipartFile} parameter.
     *
     * <p>The {@code @RequestParam} alone is enough to make Spring resolve the multipart request —
     * and with the default eager resolution, {@code DispatcherServlet} has already parsed the whole
     * body by the time this method is called either way. What the handler's input stream yields is
     * therefore zero bytes; the file is sitting, fully buffered, in the container's multipart parts.
     */
    @PostMapping(value = "/input-stream", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public LegacyStreamResult inputStream(@RequestParam("metadata") String metadataJson,
                                          HttpServletRequest request)
            throws IOException, ServletException {
        long partBytes = -1;
        Part filePart = request.getPart("file");
        if (filePart != null) {
            partBytes = filePart.getSize();
        }
        long streamedBytes = 0;
        try (InputStream in = request.getInputStream()) {
            byte[] buffer = new byte[8192];
            int read;
            while ((read = in.read(buffer)) != -1) {
                streamedBytes += read;
            }
        }
        return new LegacyStreamResult(streamedBytes, partBytes);
    }

    /**
     * The conventional endpoint: the whole upload is received and spooled by the container before
     * this method is invoked, then read from the spooled part. It works, right up until the file is
     * larger than the heap (with a large {@code file-size-threshold}) or the spool disk, and it is
     * capped by Spring's multipart settings rather than by anything the application controls.</p>
     */
    @PostMapping(value = "/multipart-file", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public ResponseEntity<UploadResult> multipartFile(@RequestParam("metadata") String metadataJson,
                                                      @RequestParam("file") MultipartFile file)
            throws IOException {
        long startedAt = System.nanoTime();
        UploadMetadata metadata = metadataCodec.decode(metadataJson);
        StorageSpec spec = new StorageSpec(UUID.randomUUID().toString(), sanitize(metadata.filename()),
                metadata.contentType());
        StoredUpload stored;
        try (InputStream in = file.getInputStream()) {
            stored = storage.store(in, spec);
        }
        long elapsedMillis = (System.nanoTime() - startedAt) / 1_000_000;
        return ResponseEntity.status(HttpStatus.CREATED)
                .body(new UploadResult(stored.key(), spec.filename(), stored.size(), stored.sha256(),
                        elapsedMillis));
    }
}
