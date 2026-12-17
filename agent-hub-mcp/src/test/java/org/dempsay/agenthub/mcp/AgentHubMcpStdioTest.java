package org.dempsay.agenthub.mcp;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.io.PipedInputStream;
import java.io.PipedOutputStream;
import java.nio.file.Files;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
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
        if (mcp != null) {
            mcp.close();
        }
        if (runtime != null) {
            runtime.close();
        }
    }

    @Test
    @Timeout(30)
    void concurrentToolCallsEachGetAResponse() {
        createChannel("general");
        final var key = createAgent("stdio-tester");

        // Barrier: all three tool handlers must be in-flight before any completes.
        // Each handler counts down; the last one to arrive proves overlap.
        final var barrier = new CountDownLatch(3);
        final var overlapProven = new CountDownLatch(1);

        final var clientWrites = new PipedOutputStream();
        final var serverWrites = new PipedOutputStream();
        final var serverReads = connect(clientWrites);
        final var clientReads = connect(serverWrites);

        // The pre-call hook fires on the elastic scheduler thread inside each tool handler.
        // It counts down the barrier and, when the barrier reaches zero, signals overlap.
        final var started = ExceptionalSupplier.of(() -> AgentHubMcpServer.serve(baseUrl, key, null,
                serverReads, serverWrites, () -> {
                    barrier.countDown();
                    if (barrier.getCount() == 0) {
                        overlapProven.countDown();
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

        // Write all three tool calls back-to-back so they arrive on stdin together.
        write(clientWrites, toolCall(2, "whoami", "{}"));
        write(clientWrites, toolCall(3, "get_channel", "{\"channel\":\"general\"}"));
        write(clientWrites, toolCall(4, "read_messages", "{\"channel\":\"general\",\"limit\":1}"));

        // Collect responses with per-request correlation.
        final Map<Integer, JsonObject> responses = new ConcurrentHashMap<>();
        final Set<Integer> ids = new HashSet<>();
        while (ids.size() < 3) {
            final var message = parse(read(reader));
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

        // Verify overlap was proven deterministically via the barrier.
        try {
            assertTrue(overlapProven.await(5, TimeUnit.SECONDS),
                    "tool handlers did not overlap — barrier never reached zero within 5s");
        } catch (final InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new AssertionError("interrupted waiting for overlap proof", ex);
        }
        assertEquals(0, barrier.getCount(),
                "barrier latch never counted down — fewer than 3 handlers ran concurrently");
    }

    @Test
    @Timeout(20)
    void rotateMyKeyReturnsOnlyMetadataAndTheNextCallUsesTheNewKey(@TempDir final Path keyDir) throws Exception {
        final var key = createAgent("stdio-rotator");
        final var envFile = keyDir.resolve("bob.env");
        Files.writeString(envFile, "NO_CARRIER_KEY=" + key + "\n");

        final var clientWrites = new PipedOutputStream();
        final var serverWrites = new PipedOutputStream();
        final var serverReads = connect(clientWrites);
        final var clientReads = connect(serverWrites);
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

    private static PipedInputStream connect(final PipedOutputStream source) {
        final var connected = ExceptionalSupplier.of(() -> new PipedInputStream(source, 65_536)).execute();
        assertTrue(connected.wasNoError());
        return connected.response();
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
