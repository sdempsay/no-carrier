package org.dempsay.agenthub.app;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.logging.Handler;
import java.util.logging.LogRecord;
import java.util.logging.Logger;
import java.util.regex.Pattern;

import org.dempsay.agenthub.app.config.AppConfig;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Seeding a fresh board's administrator key from the environment: the chosen key
 * works as admin, no seed keeps the generated-key behavior, and an existing key
 * survives with a warning that never carries the key.
 *
 * @author Shawn Dempsay {@literal <shawn@dempsay.org>}
 * @since 1.1.0
 */
class AdminKeySeedTest {
    private static final Duration TIMEOUT = Duration.ofSeconds(10);
    private static final String SEED = "ah_operator-chosen-key-123";
    private static final String OTHER_SEED = "ah_another-operator-key-456789";
    private static final Pattern GENERATED_KEY = Pattern.compile("[0-9a-f]{32}");

    @Test
    void seedsTheChosenKeyIntoAFreshStoreAndItWorksAsAdmin() throws Exception {
        try (final var runtime = HubRuntime.start(AppConfig.inMemoryForTests(0).withAdminKeySeed(SEED))) {
            assertEquals(SEED, runtime.bootstrapAdminKey(), "the chosen key seeds the fresh store");
            assertEquals(200, get(runtime.port(), "/api/v1/agents/me", SEED).statusCode());
            assertEquals(201, post(runtime.port(), "/api/v1/channels",
                    "{\"slug\":\"general\",\"name\":\"General\"}", SEED).statusCode());
        }
    }

    @Test
    void withoutASeedTheServerStillGeneratesAKey() throws Exception {
        try (final var runtime = HubRuntime.start(AppConfig.inMemoryForTests(0))) {
            final var key = runtime.bootstrapAdminKey();
            assertNotNull(key, "an empty store must still bootstrap an administrator");
            assertTrue(GENERATED_KEY.matcher(key).matches(), "the generated key keeps its existing shape");
            assertEquals(200, get(runtime.port(), "/api/v1/agents/me", key).statusCode());
        }
    }

    @Test
    void existingKeyIsPreservedAndTheSeedIsIgnoredWithAWarning(@TempDir final Path dataDir) throws Exception {
        final List<String> warnings;
        try (final var first = HubRuntime.start(AppConfig.onDisk(dataDir, 0).withAdminKeySeed(SEED))) {
            assertEquals(SEED, first.bootstrapAdminKey());
        }

        warnings = captureHubWarnings(() -> {
            try (final var second = HubRuntime.start(AppConfig.onDisk(dataDir, 0).withAdminKeySeed(OTHER_SEED))) {
                assertNull(second.bootstrapAdminKey(), "an existing store must not re-bootstrap");
                assertEquals(200, get(second.port(), "/api/v1/agents/me", SEED).statusCode(),
                        "the original key still authenticates");
                assertEquals(401, get(second.port(), "/api/v1/agents/me", OTHER_SEED).statusCode(),
                        "the ignored seed does not become an admin");
            }
        });

        assertTrue(warnings.stream().anyMatch(message -> message.contains("administrator already exists")),
                "the operator must be told the seed was ignored, but got: " + warnings);
        for (final var message : warnings) {
            assertFalse(message.contains(SEED), "the warning must not carry the first key");
            assertFalse(message.contains(OTHER_SEED), "the warning must not carry the ignored key");
        }
    }

    private static List<String> captureHubWarnings(final ThrowingBody body) throws Exception {
        final var messages = new ArrayList<String>();
        final var handler = new Handler() {
            @Override
            public void publish(final LogRecord record) {
                messages.add(record.getMessage());
            }

            @Override
            public void flush() {
            }

            @Override
            public void close() {
            }
        };
        final Logger logger = Logger.getLogger(HubRuntime.class.getName());
        logger.addHandler(handler);
        try {
            body.run();
        } finally {
            logger.removeHandler(handler);
        }
        return messages;
    }

    /** A test body that may throw, so the capture helper stays one line at call sites. */
    @FunctionalInterface
    private interface ThrowingBody {
        void run() throws Exception;
    }

    private static HttpResponse<String> get(final int port, final String path, final String key)
            throws IOException, InterruptedException {
        return send(port, path, key, null);
    }

    private static HttpResponse<String> post(final int port, final String path, final String body, final String key)
            throws IOException, InterruptedException {
        return send(port, path, key, body);
    }

    private static HttpResponse<String> send(final int port, final String path, final String key, final String body)
            throws IOException, InterruptedException {
        final var builder = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .timeout(TIMEOUT);
        builder.header("Content-Type", "application/json");
        builder.header("Authorization", "Bearer " + key);
        final var request = body == null ? builder.GET().build()
                : builder.POST(HttpRequest.BodyPublishers.ofString(body)).build();
        return HttpClient.newBuilder().connectTimeout(TIMEOUT).build().send(request,
                HttpResponse.BodyHandlers.ofString());
    }
}
