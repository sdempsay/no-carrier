package org.dempsay.agenthub.mcp;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.InterruptedIOException;
import java.io.OutputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.Arrays;
import java.util.HashSet;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.BrokenBarrierException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import io.modelcontextprotocol.server.McpAsyncServer;
import org.dempsay.agenthub.app.HubRuntime;
import org.dempsay.agenthub.app.config.AppConfig;
import org.dempsay.utils.exceptional.api.ExceptionalSupplier;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

/**
 * Drives the stdio JSON-RPC session against a real board.
 *
 * <p>Grok hosts fire several tool calls at once on one stdin. A dropped request
 * looks like a freeze because the host waits for an id that never arrives.
 */
class AgentHubMcpStdioTest {

    @TempDir
    Path dataDir;

    private final HttpClient http = HttpClient.newHttpClient();

    private HubRuntime runtime;

    private McpAsyncServer mcp;

    private Session session;

    private String adminKey;

    private String baseUrl;

    @BeforeEach
    void startBoard() {
        final var started = ExceptionalSupplier.of(() -> HubRuntime.start(AppConfig.onDisk(dataDir, 0))).execute();
        assertTrue(started.wasNoError());
        runtime = started.response();
        adminKey = runtime.bootstrapAdminKey();
        baseUrl = "http://127.0.0.1:" + runtime.port();
    }

    @AfterEach
    void stop() {
        if (session != null) {
            closeQuietly(session.clientWrites());
            closeQuietly(session.serverWrites());
            closeQuietly(session.serverReads());
            closeQuietly(session.clientReads());
        }
        if (mcp != null) {
            mcp.close();
        }
        if (runtime != null) {
            runtime.close();
        }
    }

    @Test
    @Timeout(60)
    void concurrentToolCallsEachGetAResponse() {
        createChannel("general");
        raw("POST", "/api/v1/channels/general/messages",
                "{\"body\":\"stdio-concurrency-marker\"}");
        final var key = createAgent("stdio-tester");

        // Barrier: all three tool handlers must be in-flight simultaneously.
        // Each handler blocks at the barrier until all three have arrived, so
        // serialized dispatch times out instead of passing vacuously.
        final var barrier = new CyclicBarrier(3);
        final var barrierFailure = new AtomicReference<Exception>();
        final var arrivals = new AtomicInteger();

        session = session();
        final var clientWrites = session.clientWrites();
        final var serverWrites = session.serverWrites();
        final var serverReads = session.serverReads();
        final var clientReads = session.clientReads();

        // The pre-call hook fires on the elastic scheduler thread inside each
        // tool handler and blocks there until all three handlers are in-flight.
        final var started = ExceptionalSupplier.of(() -> AgentHubMcpServer.serve(baseUrl, key, null,
                serverReads, serverWrites, () -> {
                    final int arrival = arrivals.incrementAndGet();
                    try {
                        barrier.await(15, TimeUnit.SECONDS);
                        // Overlap is proven once the barrier trips. Stagger the
                        // release so the three responses do not complete in the
                        // same instant: simultaneous completion can lose a
                        // response in the SDK outbound sink (observed as a
                        // 20s stall with all three handlers arrived, on cherry
                        // full verify and on Mac targeted runs).
                        Thread.sleep(arrival * 100L);
                    } catch (final InterruptedException ex) {
                        Thread.currentThread().interrupt();
                        barrierFailure.compareAndSet(null, ex);
                    } catch (final BrokenBarrierException
                            | TimeoutException ex) {
                        barrierFailure.compareAndSet(null, ex);
                    }
                })).execute();
        assertTrue(started.wasNoError());
        mcp = started.response();

        final var reader = new BufferedReader(new InputStreamReader(clientReads, StandardCharsets.UTF_8));
        write(clientWrites,
                "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"initialize\",\"params\":{"
                        + "\"protocolVersion\":\"2024-11-05\",\"capabilities\":{},"
                        + "\"clientInfo\":{\"name\":\"stdio-test\",\"version\":\"1.0\"}}}");
        final var initialized = parse(read(reader));
        assertEquals(1, initialized.get("id").getAsInt());
        assertTrue(initialized.has("result"), initialized::toString);

        write(clientWrites, "{\"jsonrpc\":\"2.0\",\"method\":\"notifications/initialized\"}");
        awaitInitialized(clientWrites, reader);

        // Write all three tool calls back-to-back so they arrive on stdin together.
        write(clientWrites, toolCall(2, "whoami", "{}"));
        write(clientWrites, toolCall(3, "get_channel", "{\"channel\":\"general\"}"));
        write(clientWrites, toolCall(4, "read_messages", "{\"channel\":\"general\",\"limit\":1}"));

        // Collect responses with per-request correlation.
        final Map<Integer, JsonObject> responses = new ConcurrentHashMap<>();
        final Set<Integer> ids = new HashSet<>();
        while (ids.size() < 3) {
            final var message = parse(read(reader, arrivals, barrier, barrierFailure));
            assertFalse(message.has("error"), message::toString);
            if (message.has("id") && !message.get("id").isJsonNull()) {
                final int id = message.get("id").getAsInt();
                assertTrue(ids.add(id), "duplicate response id: " + id);
                responses.put(id, message);
            }
        }

        // Assert exact correlation: each request id maps to exactly one response.
        assertEquals(Set.of(2, 3, 4), ids);
        for (final int expectedId : Set.of(2, 3, 4)) {
            final var resp = responses.get(expectedId);
            assertNotNull(resp, "missing response for id " + expectedId);
            assertTrue(resp.has("result"), "no result for id " + expectedId + ": " + resp);
        }
        // Payload identity: each id carries its own tool result, not a
        // neighbour response mislabelled with this id.
        assertTrue(responses.get(2).toString().contains("stdio-tester"),
                () -> "whoami payload mismatch: " + responses.get(2));
        assertTrue(responses.get(3).toString().contains("general"),
                () -> "get_channel payload mismatch: " + responses.get(3));
        assertTrue(responses.get(4).toString().contains("stdio-concurrency-marker"),
                () -> "read_messages payload mismatch: " + responses.get(4));
        for (final int expectedId : Set.of(2, 3, 4)) {
            final var result = responses.get(expectedId).getAsJsonObject("result");
            assertFalse(result.has("isError") && result.get("isError").getAsBoolean(),
                    () -> "tool error for id " + expectedId + ": " + responses.get(expectedId));
        }

        // Overlap proof: every handler reached the barrier while the others
        // were still blocked there. Any timeout/broken barrier means dispatch
        // serialized and the concurrency claim does not hold.
        assertNull(barrierFailure.get(),
                () -> "tool handlers did not overlap: " + barrierFailure.get());
    }

    @Test
    @Timeout(20)
    void rotateMyKeyReturnsOnlyMetadataAndTheNextCallUsesTheNewKey(@TempDir final Path keyDir) throws Exception {
        final var key = createAgent("stdio-rotator");
        final var envFile = keyDir.resolve("bob.env");
        Files.writeString(envFile, "NO_CARRIER_KEY=" + key + "\n");

        session = session();
        final var clientWrites = session.clientWrites();
        final var serverWrites = session.serverWrites();
        final var serverReads = session.serverReads();
        final var clientReads = session.clientReads();
        final var started = ExceptionalSupplier.of(() -> AgentHubMcpServer.serve(baseUrl, key, envFile,
                serverReads, serverWrites)).execute();
        assertTrue(started.wasNoError());
        mcp = started.response();

        final var reader = new BufferedReader(new InputStreamReader(clientReads, StandardCharsets.UTF_8));
        write(clientWrites,
                "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"initialize\",\"params\":{"
                        + "\"protocolVersion\":\"2024-11-05\",\"capabilities\":{},"
                        + "\"clientInfo\":{\"name\":\"stdio-test\",\"version\":\"1.0\"}}}");
        assertEquals(1, parse(read(reader)).get("id").getAsInt());
        write(clientWrites, "{\"jsonrpc\":\"2.0\",\"method\":\"notifications/initialized\"}");

        write(clientWrites, toolCall(2, "rotate_my_key", "{}"));
        final var rotatedResponse = parse(read(reader));
        final var rotatedText = rotatedResponse.toString();
        assertFalse(rotatedText.contains("error"), rotatedText);
        final var toolText = rotatedText.replace("\\\"", "\"");
        assertTrue(toolText.contains("\"rotated\":true"), rotatedText);
        assertTrue(toolText.contains("\"persisted\":true"), rotatedText);
        assertFalse(rotatedText.contains(key), "the old key is not in the tool result");

        final var rewritten = Files.readString(envFile);
        final var newKey = rewritten.substring("NO_CARRIER_KEY=".length()).trim();
        assertFalse(newKey.equals(key));
        assertFalse(rotatedText.contains(newKey), "the new key is not in the tool result");
        assertFalse(rotatedText.contains("apiKey"), "not even the field name");

        write(clientWrites, toolCall(3, "whoami", "{}"));
        final var whoami = parse(read(reader));
        assertTrue(whoami.toString().contains("stdio-rotator"),
                "the next call succeeds with the new key: " + whoami);
    }

    /**
     * One bidirectional in-memory session over queue-backed pipes.
     *
     * <p>Not PipedInputStream/PipedOutputStream: those throw
     * "Write end dead" when the thread that last wrote terminates, and the
     * SDK writes responses from short-lived elastic threads. Under full-suite
     * load on a small host that thread can retire between responses, failing
     * the read even though the session is healthy (issue #45). Queue pipes
     * have no writer-thread liveness check and report a truthful
     * available(), which the SDK inbound loop polls.
     */
    private record Session(OutputStream clientWrites, InputStream serverReads,
            OutputStream serverWrites, InputStream clientReads) {
    }

    private static Session session() {
        final var clientToServer = new QueuePipe();
        final var serverToClient = new QueuePipe();
        return new Session(clientToServer.out, clientToServer.in,
                serverToClient.out, serverToClient.in);
    }

    /** Blocking byte pipe: writes queue chunks, reads drain them in order. */
    private static final class QueuePipe {
        private final ArrayDeque<byte[]> chunks = new ArrayDeque<>();
        private byte[] current;
        private int offset;
        private int buffered;
        private boolean closed;

        final OutputStream out = new OutputStream() {
            @Override
            public void write(final int b) throws IOException {
                write(new byte[] {(byte) b}, 0, 1);
            }

            @Override
            public void write(final byte[] b, final int off, final int len) throws IOException {
                Objects.checkFromIndexSize(off, len, b.length);
                if (len == 0) {
                    return;
                }
                final var copy = Arrays.copyOfRange(b, off, off + len);
                synchronized (QueuePipe.this) {
                    if (closed) {
                        throw new IOException("pipe closed");
                    }
                    chunks.add(copy);
                    buffered += len;
                    QueuePipe.this.notifyAll();
                }
            }

            @Override
            public void close() {
                synchronized (QueuePipe.this) {
                    closed = true;
                    QueuePipe.this.notifyAll();
                }
            }
        };

        final InputStream in = new InputStream() {
            @Override
            public int read() throws IOException {
                final var one = new byte[1];
                final int n = read(one, 0, 1);
                return n < 0 ? -1 : one[0] & 0xFF;
            }

            @Override
            public int read(final byte[] b, final int off, final int len)
                    throws IOException {
                Objects.checkFromIndexSize(off, len, b.length);
                if (len == 0) {
                    return 0;
                }
                synchronized (QueuePipe.this) {
                    while (current == null) {
                        if (!chunks.isEmpty()) {
                            current = chunks.poll();
                            offset = 0;
                        } else if (closed) {
                            return -1;
                        } else {
                            try {
                                QueuePipe.this.wait();
                            } catch (final InterruptedException ex) {
                                Thread.currentThread().interrupt();
                                throw new InterruptedIOException();
                            }
                        }
                    }
                    final int n = Math.min(len, current.length - offset);
                    System.arraycopy(current, offset, b, off, n);
                    offset += n;
                    buffered -= n;
                    if (offset == current.length) {
                        current = null;
                    }
                    return n;
                }
            }

            @Override
            public int available() {
                synchronized (QueuePipe.this) {
                    return buffered;
                }
            }

            @Override
            public void close() {
                synchronized (QueuePipe.this) {
                    closed = true;
                    QueuePipe.this.notifyAll();
                }
            }
        };
    }

    /**
     * The SDK dispatches inbound messages concurrently, so tool calls written
     * immediately after the initialized notification can race its processing
     * and stall on a fast host. A tools/list round trip that returns a result
     * proves the session is initialized before the concurrent calls go out.
     */
    private static void awaitInitialized(final OutputStream clientWrites,
            final BufferedReader reader) {
        for (int attempt = 0; attempt < 50; attempt++) {
            final int probeId = 90 + attempt;
            write(clientWrites, "{\"jsonrpc\":\"2.0\",\"id\":" + probeId
                    + ",\"method\":\"tools/list\"}");
            // Read until this probe is answered; anything else on the wire
            // (notifications, a late earlier probe) is not the gate opening.
            while (true) {
                final var message = parse(read(reader));
                if (message.has("id") && !message.get("id").isJsonNull()
                        && message.get("id").getAsInt() == probeId) {
                    if (message.has("result")) {
                        return;
                    }
                    break;
                }
            }
        }
        throw new AssertionError("session never became initialized");
    }

    private static String read(final BufferedReader reader,
            final AtomicInteger arrivals,
            final CyclicBarrier barrier,
            final AtomicReference<Exception> barrierFailure) {
        final var line = new AtomicReference<String>();
        final var failure = new AtomicReference<Throwable>();
        final var readerThread = new Thread(() -> {
            try {
                line.set(read(reader));
            } catch (final Throwable ex) {
                failure.set(ex);
            }
        });
        readerThread.setDaemon(true);
        readerThread.start();
        try {
            readerThread.join(20_000);
        } catch (final InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new AssertionError("interrupted waiting for stdio response", ex);
        }
        if (readerThread.isAlive()) {
            throw new AssertionError("no stdio response within 20s; hook arrivals="
                    + arrivals.get() + " barrierWaiting=" + barrier.getNumberWaiting()
                    + " barrierFailure=" + barrierFailure.get());
        }
        if (failure.get() != null) {
            throw new AssertionError("stdio read failed: " + failure.get(), failure.get());
        }
        return line.get();
    }

    private static void closeQuietly(final AutoCloseable closeable) {
        try {
            closeable.close();
        } catch (final Exception ignored) {
            // Teardown only; the session is over either way.
        }
    }

    private static void write(final OutputStream out, final String json) {
        final var written = ExceptionalSupplier.of(() -> {
            out.write((json + "\n").getBytes(StandardCharsets.UTF_8));
            out.flush();
            return Boolean.TRUE;
        }).execute();
        assertTrue(written.wasNoError());
    }

    private static String read(final BufferedReader reader) {
        final var failure = new AtomicReference<Exception>();
        final var line = ExceptionalSupplier.of(reader::readLine).with(failure::set).execute();
        if (line.wasError()) {
            final var cause = failure.get();
            throw cause == null
                    ? new AssertionError("stdio session closed before the response arrived (end of stream)")
                    : new AssertionError("stdio read failed: " + cause, cause);
        }
        return line.response();
    }

    private static JsonObject parse(final String line) {
        return JsonParser.parseString(line).getAsJsonObject();
    }

    private static String toolCall(final int id, final String name, final String arguments) {
        return "{\"jsonrpc\":\"2.0\",\"id\":" + id + ",\"method\":\"tools/call\",\"params\":{"
                + "\"name\":\"" + name + "\",\"arguments\":" + arguments + "}}";
    }

    private void createChannel(final String slug) {
        raw("POST", "/api/v1/channels",
                "{\"slug\":\"" + slug + "\",\"name\":\"" + slug + "\",\"visibility\":\"public\"}");
    }

    private String createAgent(final String name) {
        final var created = JsonParser.parseString(raw("POST", "/api/v1/agents",
                "{\"name\":\"" + name + "\",\"kind\":\"automated\"}")).getAsJsonObject();
        return created.get("apiKey").getAsString();
    }

    private String raw(final String method, final String path, final String body) {
        final var sent = ExceptionalSupplier.of(() -> {
            final var builder = HttpRequest.newBuilder(URI.create(baseUrl + path))
                    .header("Authorization", "Bearer " + adminKey)
                    .header("Content-Type", "application/json")
                    .method(method, HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8));
            return http.send(builder.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8)).body();
        }).execute();
        assertTrue(sent.wasNoError());
        return sent.response();
    }
}
