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
 * {@code admin channel archive|unarchive|delete|restore|list|visibility|members|rename} against a real board.
 *
 * @author Shawn Dempsay {@literal <shawn@dempsay.org>}
 */
class ChannelLifecycleCommandTest {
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
    void helpNeedsNoKeyAndEveryChangeNeedsAChannel() {
        final var help = cli("admin", "channel", "--help");
        assertEquals(0, help.exit());
        assertTrue(help.out().contains("archive|unarchive|delete|restore --channel ID_OR_SLUG"), help.out());
        for (final var command : new String[] {"archive", "unarchive", "delete", "restore"}) {
            final var missing = cli("admin", "channel", command, "--key", "k");
            assertEquals(2, missing.exit(), command);
            assertTrue(missing.err().contains("--channel is required"), missing.err());
        }
    }

    @Test
    void archiveListRestoreAndDeleteRoundTripOnARunningBoard() {
        assertEquals(201, send("POST", "/api/v1/channels", "{\"slug\":\"general\",\"name\":\"General\"}")
                .statusCode());

        final var archive = cli("admin", "channel", "archive", "--channel", "general", "--base", base, "--key",
                adminKey);
        assertEquals(0, archive.exit(), archive.err());
        assertTrue(archive.out().contains("'general' is now archived"), archive.out());
        assertFalse(cli("admin", "channel", "list", "--base", base, "--key", adminKey).out().contains("general"));
        final var all = cli("admin", "channel", "list", "--include-archived", "--base", base, "--key", adminKey);
        assertEquals(0, all.exit(), all.err());
        assertTrue(all.out().contains("general") && all.out().contains("archived"), all.out());
        assertEquals(1, cli("admin", "channel", "archive", "--channel", "general", "--base", base, "--key",
                adminKey).exit(), "already archived");

        assertEquals(0, cli("admin", "channel", "unarchive", "--channel", "general", "--base", base, "--key",
                adminKey).exit());
        final var delete = cli("admin", "channel", "delete", "--channel", "general", "--base", base, "--key",
                adminKey);
        assertEquals(0, delete.exit(), delete.err());
        assertTrue(delete.out().contains("is now deleted"), delete.out());
        assertFalse(cli("admin", "channel", "list", "--base", base, "--key", adminKey).out().contains("general"));

        final var restore = cli("admin", "channel", "restore", "--channel", "general", "--base", base, "--key",
                adminKey);
        assertEquals(0, restore.exit(), restore.err());
        assertTrue(restore.out().contains("is now restored"), restore.out());
        assertTrue(cli("admin", "channel", "list", "--base", base, "--key", adminKey).out().contains("general"));
        final var missing = cli("admin", "channel", "archive", "--channel", "nope", "--base", base, "--key",
                adminKey);
        assertEquals(1, missing.exit());
        assertTrue(missing.err().contains("NOT_FOUND"), missing.err());
    }

    @Test
    void visibilityChangesAChannelAndNeedsConfirmToExposeHistory() {
        assertEquals(201, send("POST", "/api/v1/channels",
                "{\"slug\":\"vault\",\"name\":\"Vault\",\"visibility\":\"private\"}").statusCode());
        assertTrue(cli("admin", "channel", "--help").out().contains("visibility --channel ID_OR_SLUG"));
        assertEquals(2, cli("admin", "channel", "visibility", "--visibility", "public", "--key", "k").exit());
        final var bad = cli("admin", "channel", "visibility", "--channel", "vault", "--visibility", "secret", "--key",
                "k");
        assertEquals(2, bad.exit());
        assertTrue(bad.err().contains("--visibility must be public or private"), bad.err());

        final var unconfirmed = cli("admin", "channel", "visibility", "--channel", "vault", "--visibility", "public",
                "--base", base, "--key", adminKey);
        assertEquals(1, unconfirmed.exit());
        assertTrue(unconfirmed.err().contains("confirm"), unconfirmed.err());
        assertTrue(cli("admin", "channel", "list", "--base", base, "--key", adminKey).out().contains("vault"),
                "an administrator sees a private channel in the list now");

        final var opened = cli("admin", "channel", "visibility", "--channel", "vault", "--visibility", "public",
                "--confirm", "--base", base, "--key", adminKey);
        assertEquals(0, opened.exit(), opened.err());
        assertTrue(opened.out().contains("'vault' is now public"), opened.out());
        assertTrue(opened.out().contains("history"), "the exposure is spelled out: " + opened.out());
        assertTrue(cli("admin", "channel", "list", "--base", base, "--key", adminKey).out().contains("vault"));

        final var closed = cli("admin", "channel", "visibility", "--channel", "vault", "--visibility", "private",
                "--base", base, "--key", adminKey);
        assertEquals(0, closed.exit(), closed.err());
        assertTrue(closed.out().contains("'vault' is now private"), closed.out());
        assertEquals(1, cli("admin", "channel", "visibility", "--channel", "vault", "--visibility", "private",
                "--base", base, "--key", adminKey).exit(), "already private");
    }

    @Test
    void renameChangesTheSlugKeepsTheOldOneReservedAndRefusesATakenOne() {
        assertEquals(201, send("POST", "/api/v1/channels", "{\"slug\":\"ops\",\"name\":\"Ops\"}").statusCode());
        assertEquals(201, send("POST", "/api/v1/channels", "{\"slug\":\"taken\",\"name\":\"Taken\"}")
                .statusCode());
        assertTrue(cli("admin", "channel", "--help").out().contains("rename --channel ID_OR_SLUG --new-slug NEW"));
        assertEquals(2, cli("admin", "channel", "rename", "--new-slug", "operations", "--key", "k").exit());
        final var noSlug = cli("admin", "channel", "rename", "--channel", "ops", "--key", "k");
        assertEquals(2, noSlug.exit());
        assertTrue(noSlug.err().contains("--new-slug is required"), noSlug.err());

        final var renamed = cli("admin", "channel", "rename", "--channel", "ops", "--new-slug", "operations",
                "--name", "Operations", "--base", base, "--key", adminKey);
        assertEquals(0, renamed.exit(), renamed.err());
        assertTrue(renamed.out().contains("Renamed channel 'ops' to 'operations'"), renamed.out());
        assertTrue(cli("admin", "channel", "list", "--base", base, "--key", adminKey).out().contains("operations"));
        assertEquals(200, send("GET", "/api/v1/channels/ops", "").statusCode(), "the old slug still resolves");

        final var reserved = cli("admin", "channel", "rename", "--channel", "taken", "--new-slug", "ops", "--base",
                base, "--key", adminKey);
        assertEquals(1, reserved.exit());
        assertTrue(reserved.err().contains("CONFLICT"), reserved.err());
        final var missing = cli("admin", "channel", "rename", "--channel", "nope", "--new-slug", "other", "--base",
                base, "--key", adminKey);
        assertEquals(1, missing.exit());
        assertTrue(missing.err().contains("NOT_FOUND"), missing.err());
    }

    @Test
    void membersCanBeAddedListedChangedAndRemovedFromTheCommandLine() {
        assertEquals(201, send("POST", "/api/v1/channels",
                "{\"slug\":\"vault\",\"name\":\"Vault\",\"visibility\":\"private\"}").statusCode());
        final var agent = send("POST", "/api/v1/agents", "{\"name\":\"alice\",\"kind\":\"automated\"}");
        final var agentId = JsonParser.parseString(agent.body()).getAsJsonObject().getAsJsonObject("agent").get("id")
                .getAsString();
        assertTrue(cli("admin", "channel", "--help").out().contains("members add --channel ID_OR_SLUG --agent ID"));
        assertEquals(2, cli("admin", "channel", "members", "--key", "k").exit());
        assertEquals(2, cli("admin", "channel", "members", "add", "--agent", agentId, "--key", "k").exit());
        assertEquals(2, cli("admin", "channel", "members", "add", "--channel", "vault", "--key", "k").exit());
        final var badRole = cli("admin", "channel", "members", "add", "--channel", "vault", "--agent", agentId,
                "--role", "boss", "--key", "k");
        assertEquals(2, badRole.exit());
        assertTrue(badRole.err().contains("--role must be owner, moderator, or member"), badRole.err());

        final var added = cli("admin", "channel", "members", "add", "--channel", "vault", "--agent", agentId,
                "--base", base, "--key", adminKey);
        assertEquals(0, added.exit(), added.err());
        assertTrue(added.out().contains("is now member of 'vault'"), added.out());
        final var promoted = cli("admin", "channel", "members", "add", "--channel", "vault", "--agent", agentId,
                "--role", "owner", "--base", base, "--key", adminKey);
        assertEquals(0, promoted.exit(), promoted.err());
        assertTrue(promoted.out().contains("is now owner of 'vault'"), promoted.out());
        final var listed = cli("admin", "channel", "members", "list", "--channel", "vault", "--base", base, "--key",
                adminKey);
        assertEquals(0, listed.exit(), listed.err());
        assertTrue(listed.out().contains(agentId + "  owner"), listed.out());

        final var removed = cli("admin", "channel", "members", "remove", "--channel", "vault", "--agent", agentId,
                "--base", base, "--key", adminKey);
        assertEquals(0, removed.exit(), removed.err());
        assertTrue(removed.out().contains("was removed from 'vault'"), removed.out());
        assertFalse(cli("admin", "channel", "members", "list", "--channel", "vault", "--base", base, "--key",
                adminKey).out().contains(agentId));
        final var history = cli("admin", "channel", "members", "list", "--channel", "vault", "--include-revoked",
                "--base", base, "--key", adminKey);
        assertTrue(history.out().contains(agentId + "  owner  removed"), history.out());
        final var again = cli("admin", "channel", "members", "remove", "--channel", "vault", "--agent", agentId,
                "--base", base, "--key", adminKey);
        assertEquals(1, again.exit());
        assertTrue(again.err().contains("NOT_FOUND"), again.err());
    }

    private Result cli(final String... args) {
        outBytes.reset();
        errBytes.reset();
        final var exit = AgentHubCli.run(args, out, err, TestConsoles.nonInteractive());
        return new Result(exit, outBytes.toString(StandardCharsets.UTF_8), errBytes.toString(StandardCharsets.UTF_8));
    }

    private HttpResponse<String> send(final String method, final String path, final String payload) {
        final var builder = HttpRequest.newBuilder(URI.create(base + path))
                .header("Authorization", "Bearer " + adminKey)
                .header("Content-Type", "application/json")
                .method(method, HttpRequest.BodyPublishers.ofString(payload));
        final var response = ExceptionalSupplier.of(() ->
                HttpClient.newHttpClient().send(builder.build(), HttpResponse.BodyHandlers.ofString())).execute();
        assertTrue(response.wasNoError());
        return response.response();
    }

    private record Result(int exit, String out, String err) {
    }
}
