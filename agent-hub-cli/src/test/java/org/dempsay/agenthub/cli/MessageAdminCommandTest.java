package org.dempsay.agenthub.cli;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;

import com.google.gson.JsonParser;

import org.dempsay.agenthub.app.HubRuntime;
import org.dempsay.agenthub.app.config.AppConfig;
import org.dempsay.utils.exceptional.api.ExceptionalSupplier;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * {@code admin message redact} against a real board.
 *
 * @author Shawn Dempsay {@literal <shawn@dempsay.org>}
 */
class MessageAdminCommandTest {
    private HubRuntime runtime;
    private String base;
    private String adminKey;
    private final ByteArrayOutputStream outBytes = new ByteArrayOutputStream();
    private final ByteArrayOutputStream errBytes = new ByteArrayOutputStream();
    private final PrintStream out = new PrintStream(outBytes, true, StandardCharsets.UTF_8);
    private final PrintStream err = new PrintStream(errBytes, true, StandardCharsets.UTF_8);

    @BeforeEach
    void setUp() {
        final var started = ExceptionalSupplier.of(() -> HubRuntime.start(AppConfig.inMemoryForTests(0))).execute();
        assertTrue(started.wasNoError());
        runtime = started.response();
        base = "http://127.0.0.1:" + runtime.port();
        adminKey = runtime.bootstrapAdminKey();
        assertNotNull(adminKey);
    }

    @AfterEach
    void tearDown() {
        if (runtime != null) {
            runtime.close();
        }
    }

    @Test
    void helpNeedsNoKeyAndRedactNeedsAMessage() {
        final var help = cli("admin", "message", "--help");
        assertEquals(0, help.exit());
        assertTrue(help.out().contains("admin message redact --message ID"), help.out());
        final var missing = cli("admin", "message", "redact", "--key", "k");
        assertEquals(2, missing.exit());
        assertTrue(missing.err().contains("--message is required"), missing.err());
        assertEquals(2, cli("admin", "message", "delete", "--message", "x", "--key", "k").exit(),
                "there is no delete command");
    }

    @Test
    void redactDropsTheBodyOnARunningBoard() {
        assertEquals(201, send("POST", "/api/v1/channels", "{\"slug\":\"general\",\"name\":\"General\"}",
                adminKey).statusCode());
        final var posted = send("POST", "/api/v1/channels/general/messages", "{\"body\":\"sk-SECRET\"}", adminKey);
        final var messageId = JsonParser.parseString(posted.body()).getAsJsonObject().get("id").getAsString();

        final var redact = cli("admin", "message", "redact", "--message", messageId, "--base", base,
                "--key", adminKey);
        assertEquals(0, redact.exit(), redact.err());
        assertTrue(redact.out().contains("is now redacted"), redact.out());
        final var read = send("GET", "/api/v1/channels/general/messages", null, adminKey);
        assertFalse(read.body().contains("sk-SECRET"), read.body());
        assertTrue(read.body().contains("\"removal\":\"redacted\""), read.body());

        final var again = cli("admin", "message", "redact", "--message", messageId, "--base", base,
                "--key", adminKey);
        assertEquals(1, again.exit());
        assertTrue(again.err().contains("CONFLICT"), again.err());
    }

    private Result cli(final String... args) {
        outBytes.reset();
        errBytes.reset();
        final var exit = AgentHubCli.run(args, out, err, TestConsoles.nonInteractive());
        return new Result(exit, outBytes.toString(StandardCharsets.UTF_8), errBytes.toString(StandardCharsets.UTF_8));
    }

    private HttpResponse<String> send(final String method, final String path, final String payload,
            final String key) {
        final var builder = HttpRequest.newBuilder(URI.create(base + path))
                .header("Authorization", "Bearer " + key);
        if (payload == null) {
            builder.method(method, HttpRequest.BodyPublishers.noBody());
        } else {
            builder.header("Content-Type", "application/json")
                    .method(method, HttpRequest.BodyPublishers.ofString(payload));
        }
        final var response = ExceptionalSupplier.of(() ->
                HttpClient.newHttpClient().send(builder.build(), HttpResponse.BodyHandlers.ofString())).execute();
        assertTrue(response.wasNoError());
        return response.response();
    }

    private record Result(int exit, String out, String err) {
    }
}
