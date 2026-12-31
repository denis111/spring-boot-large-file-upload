# Streaming large file uploads — companion project

Companion code for the series **[Streaming Large File Uploads in Java Without Killing Your Server](https://denis111.hashnode.dev/streaming-large-file-uploads)**.

- **Part 1 (`webflux/`, published)** — one Spring Boot WebFlux application that accepts an upload and
  writes it to disk *as the bytes arrive*, plus deliberately-broken endpoints that reproduce the ways
  this normally goes wrong. Every claim in the article is checked by a test.
- **Part 2 (`servlet/`, published)** — [Streaming Large File Uploads on the Servlet
  Stack](https://denis111.hashnode.dev/streaming-large-file-uploads-on-the-servlet-stack): the same
  guarantees on the servlet stack, for applications that cannot move off blocking JPA/JDBC — a
  dedicated servlet around `request.getInputStream()`, an incremental multipart parser, bounded
  buffers, your own size ceiling, disconnect cleanup, and the thread-pool/backlog policy that
  replaces reactive backpressure. Every claim is pinned by a test here too.

```
./mvnw verify                        # build all modules + fast tests
./mvnw verify -DskipITs=false        # + the proofs: 512MB through a 256MB heap, per module
```

---

## The finding that drives the article

Most WebFlux upload tutorials are subtly wrong in the same way. Spring's own reference says it plainly:

> To parse multipart data in streaming fashion, you can use the `Flux<PartEvent>` returned from the
> `PartEventHttpMessageReader` **instead of using `@RequestPart`, as that implies `Map`-like access to
> individual parts by name and, hence, requires parsing multipart data in full.**

So `@RequestPart` — in *any* form — cannot stream:

| Signature | What actually happens |
|---|---|
| `@RequestPart("file") MultipartFile` | Servlet stack: whole body buffered before your handler runs |
| `@RequestPart("file") FilePart` | WebFlux: whole part buffered to memory, then to a temp file (`.multipart`) before your handler runs |
| `@RequestPart("file") Flux<DataBuffer>` | WebFlux: joined into a **single** buffer capped by `max-in-memory-size` → **413** for anything over 256KB |
| `@RequestBody Flux<PartEvent>` | **Actually streams.** Events arrive as the body is parsed |

Boot's own configuration metadata agrees with the third row: `spring.webflux.multipart.file-storage-directory`
is documented as *"Directory used to store file parts larger than `maxInMemorySize`... **Ignored when using
the PartEvent streaming support**"*, and the old `spring.webflux.multipart.streaming` flag was deprecated
with the reason *"Replaced by the PartEventHttpMessageReader and the PartEvent API."*

This project implements the fourth row, and keeps the other three as runnable counter-examples.

---

## Run it

Requires a JDK (built and tested on JDK 25). Maven is not needed — the wrapper downloads it.

```bash
./mvnw -pl webflux spring-boot:run     # Part 1: WebFlux
./mvnw -pl servlet spring-boot:run     # Part 2: servlet stack (same URL, port and request shape)
```

Then open <http://localhost:8080> for a small upload page with a progress bar, or use curl. The
curl command below works against either module: the servlet endpoint accepts the same
`multipart/form-data` request with `metadata` first and `file` second.

### curl

The **metadata part must come before the file part**, and must be a plain form field (no `@`, no
`type=`): the server parses parts in order in a single pass, so there is no second chance to look it up.

```bash
# a file to play with: 512MB of zeros
head -c 536870912 /dev/zero > big.bin        # macOS/Linux
fsutil file createnew big.bin 536870912      # Windows

curl -X POST http://localhost:8080/api/upload \
  -F 'metadata={"filename":"big.bin","contentType":"application/octet-stream"}' \
  -F 'file=@big.bin'
```

```json
{"id":"0cc7d19b-...","filename":"big.bin","size":536870912,
 "sha256":"9acca8e8c22201155389f65abbf6bc9723edc7384ead80503839f49dcc56d767",
 "elapsedMillis":14351}
```

The digest is computed during the same single pass, so it costs nothing extra — if the bytes on disk
ever differ from what was sent, you find out immediately.

---

## The proof

`LargeUploadMemoryIT` starts the packaged jar as a **separate process** with `-Xmx256m`, uploads a
payload generated on the fly (no giant temp file anywhere), and checks the result byte for byte:

| Endpoint | Payload at a 256MB heap | Result |
|---|---|---|
| `POST /api/upload` (`Flux<PartEvent>`) | 512MB | **201**, digest matches, heap never comes close |
| `POST /api/legacy/join` (`join()` bridge) | 512MB | **OutOfMemoryError**, process exits |

Both tests upload the same bytes with the same heap; only the endpoint changes. The child JVM runs
with `-XX:MaxDirectMemorySize=256m` and `-Dio.netty.leakDetection.level=advanced` (10% sampling); a
third, 8MB upload runs with `paranoid` because full per-buffer tracking is roughly 100× slower and
would turn the 512MB proof into a half-hour test. All three assert that no Netty buffer leak is
reported.

There is a second, sharper test in `WritesWhileUploadingTest`: the client sends **one** chunk and then
refuses to send the rest until it observes bytes on disk on the server side. A buffering server cannot
pass it — it would never write anything before the body completes, and the client would wait forever.
The streaming endpoint passes it with ~59KB on disk while the other 4MB is still unsent.

### Part 2 (servlet): the same proof, plus the resolver bypass

`servlet`'s `LargeUploadMemoryIT` repeats the heap measurement against the servlet endpoint and the
conventional alternative:

| Endpoint | Payload at a 256MB heap | Result |
|---|---|---|
| `POST /api/upload` (dedicated servlet, `request.getInputStream()`) | 512MB | **201**, digest matches, heap never comes close |
| `POST /api/legacy/multipart-file` (`MultipartFile`, 1GB in-memory threshold) | 512MB | **OutOfMemoryError**, process exits |

The fast suite pins the rest of the servlet-stack claims:

- **Resolver bypass.** With `spring.servlet.multipart.max-file-size=1KB` and `max-request-size=4KB`
  and a counting multipart resolver installed, a 4MB `POST /api/upload` returns **201**, the resolver
  is called **zero** times, and the multipart temp directory stays empty. The same resolver is still
  invoked for a tiny legacy Spring MVC request — so it is routing, not a disabled feature — and a 3KB
  upload to the legacy `MultipartFile` endpoint gets **413** from that same 1KB limit.
- **The bad advice is broken.** `/api/legacy/input-stream` (a multipart handler that calls
  `request.getInputStream()`) reads **0 bytes**; the container had already parsed the 512KB file into
  the `file` part.
- **`MultipartFile` is capped and spooled.** With a 1MB `max-file-size`, a 2MB upload to
  `/api/legacy/multipart-file` gets **413**; and a raw socket paused mid-upload observes the part
  already being written to the multipart temp directory while nothing has reached storage.
- **Writes while uploading.** The same adversarial client as Part 1 (send part of the body, wait for
  bytes on disk, then send the rest) passes against the servlet endpoint.
- **Disconnect cleanup.** A client that sends 1MB of a 4MB upload and resets the connection leaves
  no `.part` file and no final file.
- **Bounded threads.** With `upload.max-concurrent-uploads=1`, a second upload attempted while the
  first is paused gets **503** with `Retry-After: 5`; the first completes with **201**, and the next
  upload is accepted once the slot is free.
- **Bounded requests.** An unexpected part is rejected with **400** (and an already-committed file is
  rolled back); a 9th part exceeds `upload.max-parts`; and seven padded 60KB metadata parts plus a
  2MB file exceed the total body ceiling (`max-bytes + max-metadata-bytes + 64KB`) and get **413**.
- **Timeouts.** With the limits shortened for the test (`max-duration=1500ms`,
  `read-stall-timeout=1000ms`), a client trickling a byte at a time gets **408** at the deadline, and
  a client that stops sending is ended by Tomcat's upload stall timeout; both delete the partial
  file and release the upload slot.
- **Storage failures stay server-side.** A failing storage root returns a generic **500** problem
  detail; the path-bearing exception is logged, not echoed.
- **Parser edge cases.** Boundary markers split across read sizes of 1–16, 31, 64, 257, 1024 and
  8192 bytes (with parser buffers as small as 7 bytes), boundary-like lines without a CRLF/`--`
  suffix treated as content, content ending in CRLF, malformed framing, oversized preambles and
  missing closing boundaries are covered by unit tests.

On the machine used for Part 1 (Windows 11, JDK 25, loopback), a 512MB upload to the servlet
endpoint through a 256MB heap took **19.4s** with curl (server-reported 18.6s, ~28MB/s), and 128MB
took ~3.0s (~45MB/s). The server is not the bottleneck in either test client: `java.net.http.HttpClient`'s
chunked `InputStream` publisher was ~10× slower than curl on the same server, so the proof IT streams
the generated payload over a raw socket.

---

## How it works

```
POST /api/upload
   └── @RequestBody Flux<PartEvent>                       PartEventHttpMessageReader: no full parse
        └── windowUntil(PartEvent::isLast)                one window per part
             └── concatMap(...)                           parts handled strictly in order
                  ├── metadata (form field) → JSON → UploadMetadata
                  └── file → StorageBackend.store(Flux<DataBuffer>)
                       └── size ceiling + SHA-256 (one pass)
                            └── copy to heap
                                 └── DataBufferUtils.write(..., AsynchronousFileChannel)
                                      └── <uuid>.part  ──close+rename──▶  <uuid>
```

Four things in that picture are easy to get wrong, and each has a comment in the code explaining it:

- **Buffer release.** `DataBufferUtils.write` does *not* release the buffers it writes — it re-emits
  them. Whoever subscribes must release them, or pooled off-heap memory leaks. This is the single most
  common bug in hand-rolled streaming code.
- **Partial files.** When the stream fails or the client disconnects, the bytes already written stay on
  disk. The temp file is deleted on error *and* on cancellation, and the final file appears only via an
  atomic rename, so a half-written upload is never visible under the key a caller was given.
- **Pooled direct buffers.** Handing Netty's buffers straight to a file channel does not work on every
  platform — see the note below. Each chunk is copied to the heap first, which costs one memcpy apiece.
- **Early rejection.** The size ceiling is checked as bytes flow past, so an oversized upload is
  rejected mid-stream instead of after the whole file has been received. The trade-off is real and
  worth knowing: when you abort mid-upload, the client may see the connection drop before your error
  body arrives. Reject cheap things before the body starts, and drain before erroring if the caller
  needs a clean response.

### Which knob does what

Getting this wrong is easy, because several settings sound like they should bound the upload and don't.

| Setting | What it really controls | Effect on a streamed upload |
|---|---|---|
| `upload.decoder-chunk-size` | Reactor Netty's `maxChunkSize` | **The throughput knob.** How much body arrives per part event |
| `spring.webflux.multipart.max-in-memory-size` | `@RequestPart` spill threshold; form-field size for `PartEvent` | Nothing — the file stream is not held anywhere |
| `spring.webflux.multipart.max-disk-usage-per-part` | Ceiling per part on both readers, enforced mid-stream | This is the framework's hard limit → 413 |
| `spring.webflux.multipart.max-parts` | Number of parts in the request | Not a size limit |
| `upload.max-bytes` | Our own ceiling, enforced as bytes flow past | Our 413, with a useful problem detail |
| `spring.http.codecs.max-in-memory-size` | Aggregated decodes (JSON, `byte[]`, `@RequestPart Flux<DataBuffer>`) | Only matters for the legacy endpoints |

There are two ceilings on purpose: the framework's is set slightly higher so that ours trips first and
the caller gets a meaningful message rather than a generic rejection.

### Part 2 (servlet): how it works

```
POST /api/upload
   └── StreamingUploadServlet (exact-path servlet; never enters DispatcherServlet)
        ├── content-type + boundary checks; upload.max-concurrent-uploads permit (503 if none)
        └── request.getInputStream()                       raw multipart framing
             └── MultipartParser                           one fixed buffer, boundary hold-back
                  ├── metadata → bounded JSON → UploadMetadata
                  └── file → StorageBackend.store(InputStream)
                       └── read buffer + size ceiling + SHA-256 (one pass)
                            └── <uuid>.part ──close+rename──▶ <uuid>
```

The same four obligations as Part 1, on blocking threads:

- **The resolver has to be kept out of the way.** Spring MVC parses any `multipart/form-data` request
  before a handler runs (`DispatcherServlet.checkMultipart` → `StandardServletMultipartResolver` →
  the container spools the parts), regardless of whether the handler declares `MultipartFile`.
  Removing `MultipartFile` does not help, and `request.getInputStream()` in the handler is already
  empty. The upload path is therefore routed to a plain `HttpServlet` registered at the exact path
  `/api/upload` — exact mappings beat `DispatcherServlet`'s `/` mapping, so the request never reaches
  Spring MVC, while every other path keeps normal multipart support. (`spring.servlet.multipart.enabled=false`
  is the simpler global alternative if the application has no other multipart endpoints.)
- **Multipart is parsed incrementally.** Because the client format stays `multipart/form-data`, the
  framing is parsed in `MultipartParser`: a fixed read buffer, the last `boundary.length + 3` bytes
  held back between refills so a boundary split across two reads is never mistaken for content, and
  each part's body exposed as an `InputStream` that ends at the next marker. Parts are processed in
  order — `metadata` before `file`, one pass — and only those two are accepted; any other part is
  rejected before its body is read. A matched boundary not followed by CRLF or `--` is treated as
  ordinary content. Boundary length, part header size (8KB/line, 16KB total), preamble (8KB),
  part count (`upload.max-parts`) and metadata size are all bounded; the whole request body is
  additionally capped at `max-bytes + max-metadata-bytes + 64KB`, so no request can hold a thread
  and an upload slot by sending data that is never stored.
- **Same cleanup and commit rules.** `FileSystemStorageBackend.store(InputStream, ...)` writes to
  `<uuid>.part`, hashes in the same pass, enforces `upload.max-bytes` before writing the offending
  chunk, closes the stream, and atomically renames into place. A `finally` block deletes the `.part`
  for every failure path, including an `IOException` from the client resetting the connection. A
  later malformed or unexpected part rolls back an already-committed file. Storage keys are
  server-generated UUIDs; the client filename never becomes a path, and client-supplied names are
  sanitized before they are logged.
- **The thread budget is explicit.** Each blocking upload holds one Tomcat worker thread for its whole
  duration. `UploadConcurrencyGate` bounds simultaneous uploads (`upload.max-concurrent-uploads`,
  default 8) and rejects the rest immediately with **503** and `Retry-After: 5`, without reading the
  body. Tomcat's own pool is bounded underneath: 32 worker threads (`server.tomcat.threads.max`), a
  64-deep executor queue (`server.tomcat.threads.max-queue-capacity`; unbounded by default), 1024
  max connections and an accept backlog of 32; requests beyond the queue are rejected rather than
  queued in memory. Two timeouts bound how long a slot can be held: `upload.read-stall-timeout`
  (default 30s) switches on Tomcat's upload read timeout so a connection that stops sending is
  aborted, and `upload.max-duration` (default 2h) is a wall-clock deadline checked on every read so
  a client trickling a byte at a time is cut off too. The policy is reject, don't queue: a
  multi-gigabyte upload queued behind slow transfers would likely time out anyway. Backpressure
  exists at the TCP level — a thread parked in `write()` stops reading the socket, so the receive
  window fills and slows the sender — but unlike WebFlux, the thread stays occupied while it happens.

The servlet endpoint is not a Spring MVC handler, so it writes its own RFC 9457 problem details
(`413`, `400`, `408`, `500`) via `ProblemDetailsWriter`; the `@RestControllerAdvice` maps exceptions
only for the legacy MVC endpoints. Storage failures are logged server-side and answered with a
generic 500 detail, never the server-side path. Errors set `Connection: close`, because parsing
stopped at the first error and the remainder of the request body was deliberately not drained.

### Which knob does what (servlet module)

| Setting | What it really controls | Applies to `POST /api/upload`? |
|---|---|---|
| `upload.max-bytes` | Our own ceiling for the file part, enforced as bytes flow past | **Yes** — the 413 with a useful detail |
| `upload.max-metadata-bytes` | Largest `metadata` part accepted | **Yes** — 413 before the file is read |
| `upload.max-parts` | Maximum multipart parts in a request (default 8); only `metadata` and `file` are accepted | **Yes** — 400 above the cap; unexpected parts are 400 |
| `upload.read-buffer-size` | Read/write chunk size (default 64KB, max 16MB) | **Yes** — memory per in-flight upload is ~2× this |
| `upload.max-concurrent-uploads` | Upload slots before rejecting with 503 + `Retry-After` | **Yes** |
| `upload.max-duration` | Wall-clock deadline for a whole upload (default 2h), checked between reads | **Yes** — 408 when exceeded |
| `upload.read-stall-timeout` | Tomcat read timeout during an upload body (default 30s); aborts a read that receives no bytes | **Yes** — ends a stalled transfer and frees its thread |
| `spring.servlet.multipart.max-file-size` / `max-request-size` | Spring MVC multipart limits (Boot defaults: 1MB / 10MB) | No — only the legacy `MultipartFile` endpoints |
| `spring.servlet.multipart.file-size-threshold` | How much of a part is held in memory before spooling (default 0 = spool at once) | No — only the legacy endpoints |
| `server.tomcat.threads.max`, `threads.max-queue-capacity`, `accept-count`, `max-connections` | Worker threads, executor queue depth, connection limits and OS backlog | Bounds the whole server; upload permits are the tighter gate |
| `server.tomcat.max-swallow-size` | How much unread body Tomcat drains after an early error response (default 2MB) | Determines whether a client sees a 413 cleanly or a closed connection |

The whole request body (preamble, headers, metadata and file together) is capped at `max-bytes +
max-metadata-bytes + 64KB`. `Content-Length` is never trusted or required: chunked uploads work (the
tests send chunked bodies), and the mid-stream byte count is the authority. Tomcat's multipart limits
(`max-part-count`, `max-part-header-size`, etc.) likewise only apply when the container parses a
multipart request — which the streaming endpoint never asks it to do; the parser carries its own
bounds instead.

### Limits that bit us during development

- **`spring.codec.max-in-memory-size` no longer exists** in Boot 4 — it is `spring.http.codecs.max-in-memory-size`.
  Tutorials using the old name silently do nothing.
- **A `metadata` part sent with an explicit content type** (`-F 'metadata={...};type=application/json'`,
  which most tutorials show) is *not* a form field as far as Spring is concerned, so it does not arrive
  as a `FormPartEvent`. The endpoint tolerates both forms and bounds the size either way.
- **Writing pooled direct buffers through `AsynchronousFileChannel` fails on Windows with a current JDK**
  with `UnsupportedOperationException: ByteBuffer derived from closeable shared sessions not supported`.
  The channel wants a stable address; these buffers do not have one. Copying each chunk to the heap
  fixes it and works everywhere.

On the servlet side:

- **Dropping `MultipartFile` from the signature changes nothing.** `request.getInputStream()` in a
  Spring MVC multipart handler is already at end-of-stream — the resolver parsed and spooled the body
  before the method was invoked (pinned by `/api/legacy/input-stream` returning 0 streamed bytes for a
  512KB file).
- **`spring.servlet.multipart.*` still exists in Boot 4, with the same defaults** (1MB file, 10MB
  request, 0B threshold) — but those settings mean nothing to the streaming endpoint, only to
  endpoints that let the resolver parse. A plain `multipart/form-data` request is parsed by
  `DispatcherServlet` regardless of the handler's parameter types, which is why the dedicated
  exact-path servlet is the fix.
- **Early rejection and `max-swallow-size`.** We stop reading when the size ceiling trips and answer
  immediately; Tomcat drains at most `max-swallow-size` (2MB by default) so the error response can
  still reach the client. An oversized upload with more than that left in flight may see the
  connection drop before the 413 body arrives — the same trade-off as Part 1, with a container knob
  that decides where the line is.
- **`accept-count` is not the request queue.** Tomcat's NIO connector keeps accepting connections up
  to `max-connections` and queues their requests in its executor, whose queue is unbounded by
  default; `accept-count` only bounds the OS listen backlog once `max-connections` is reached. The
  servlet module sets `server.tomcat.threads.max-queue-capacity: 64` so a saturated thread pool
  rejects work instead of accumulating it in memory.
- **A read timeout is per read, not per upload.** Tomcat's upload timeout (now switched on via
  `upload.read-stall-timeout`) ends a connection that stops sending, but a client trickling one byte
  per read interval keeps it alive forever. The wall-clock `upload.max-duration` is the ceiling for
  that case — checked between reads, with the stall timeout covering the blocked read in between.

---

## The deliberately broken endpoints

`/api/legacy/**` reproduces the failure modes so you can see them rather than take my word for it.
They are enabled by default (`upload.legacy-endpoints-enabled`) — **do not deploy them**; one of them
can take the process down by design.

```bash
curl -F 'metadata={"filename":"a.bin"};type=application/json' -F 'file=@a.bin' \
     http://localhost:8080/api/legacy/request-part-flux
```

| Endpoint | What it demonstrates | Pinned by |
|---|---|---|
| `/api/legacy/request-part-flux` | The article's v1 signature. Joins the part into one buffer capped at 256KB → **413** for a 1MB file | `LegacyEndpointsTest` |
| `/api/legacy/block` | The v1 snippet with `.block()`. For a file under the 256KB aggregation cap it reaches the block and fails with **500**: *"block()/blockFirst()/blockLast() are blocking, which is not supported in thread webflux-http-nio-N"*. Above the cap you never get that far — the 413 arrives first, which is its own kind of damning | `LegacyEndpointsTest` |
| `/api/legacy/join` | The bridge with the illegal blocking removed. **Works** — right up until the file exceeds the heap, which is exactly why it is a trap | `LegacyEndpointsTest`, `LargeUploadMemoryIT` |
| `/api/legacy/join` without a metadata content type | **415**, not 400: binding `@RequestPart` to a type needs the part's content type | `LegacyEndpointsTest` |

The servlet module keeps the same idea for its own two failure modes:

| Endpoint | What it demonstrates | Pinned by |
|---|---|---|
| `/api/legacy/multipart-file` | The conventional `@RequestParam MultipartFile` handler: the container receives and spools the whole body (temp file, or heap under `file-size-threshold`) before the method runs, and `spring.servlet.multipart.max-file-size` caps it (1MB here → **413** on 2MB) | `LegacyEndpointsTest`, `LargeUploadMemoryIT` |
| `/api/legacy/input-stream` | The "just use `request.getInputStream()`" advice: the resolver already parsed and consumed the body, so the handler reads **0 bytes** while the container holds the 512KB file in the part | `LegacyEndpointsTest` |

---

## Performance notes

Measured on the machine this was developed on (Windows 11, JDK 25, single connection, loopback),
uploading 512MB through the streaming endpoint with `-Xmx256m`:

| Configuration | Time | Part events |
|---|---|---|
| Default decoder chunks (8KB) | ~29s | 65,538 |
| `upload.decoder-chunk-size: 256KB` (default here) | **~14.5s** | 8,195 |

For scale, raw `dd` write throughput to the same directory on that machine is ~81MB/s, so the
end-to-end number is dominated by disk and hashing rather than by the streaming design.

Two things found by measuring rather than assuming, both of which are now reflected in the code:

- **Chunk size dominates; write batching does not.** Gathering several chunks per write to cut syscalls
  changed the time by under 5%, so it was removed.
- **That batching was also incorrect.** `bufferTimeout` emits on a timer independent of downstream
  demand, while the file writer requests one write at a time; under load it produced
  `OverflowException: Could not emit buffer due to lack of requests`. The tests missed it because it is
  timing-dependent — the curl reproducer in this README is what caught it. The remaining code path is
  strictly demand-driven, which is also what makes backpressure real.

---

## Layout

```
webflux/src/main/java/dev/denis/hugeupload/
├── api/          UploadController (@RequestBody Flux<PartEvent>), problem-detail error mapping, DTOs
├── service/      PartEventUploadService (per-part demux), UploadMetadataCodec
├── storage/      StorageBackend + FileSystemStorageBackend (the streaming write path)
├── legacy/       the labelled anti-patterns and their blocking InputStream store
├── config/       UploadProperties, NettyDecoderConfig
└── util/         Filenames (client filenames are input, never paths)
```

The repository is a Maven multi-module build: the root `pom.xml` is the parent/aggregator, `webflux/`
is the Part 1 module, and `servlet/` is the Part 2 module:

```
servlet/src/main/java/dev/denis/hugeupload/
├── api/          StreamingUploadServlet (exact-path servlet), ProblemDetailsWriter, DTOs, MVC error advice
├── service/      MultipartParser (incremental framing), StreamingUploadService,
│                 UploadConcurrencyGate, UploadMetadataCodec
├── storage/      StorageBackend + FileSystemStorageBackend (the blocking streaming write path)
├── legacy/       MultipartFile / request.getInputStream() counter-examples
├── config/       UploadProperties (validated limits), UploadServletConfig (servlet registration)
└── util/         Filenames (client filenames are input, never paths)
```

Storage keys are server-generated UUIDs. A client-supplied filename is only ever echoed back or
logged — it never touches a path.

## Requirements

JDK 25+ (tested on Temurin 25). No Maven install required; the wrapper fetches Maven 3.10.3, verified
against a pinned SHA-256.

## What's next

**Part 2 (free): the servlet stack — in `servlet/`.** The same guarantees without WebFlux —
`request.getInputStream()`, keeping the multipart resolver away from the upload, bounded buffers,
your own size ceiling, cleanup when a client disappears, and the thread-pool/backlog policy that
stops a fast client from exhausting a slow disk. Read it on
[Hashnode](https://denis111.hashnode.dev/streaming-large-file-uploads-on-the-servlet-stack), or in
the repository at [`streaming-uploads-part2-servlet.md`](streaming-uploads-part2-servlet.md).

**Part 3 (paid): the pipeline those uploads feed into.** S3 multipart upload, file-type detection from
the first few hundred bytes instead of the whole file, bounded ClamAV scanning, the fan-out that keeps
every stage on a single read of the request, plus the Quarkus implementation.
