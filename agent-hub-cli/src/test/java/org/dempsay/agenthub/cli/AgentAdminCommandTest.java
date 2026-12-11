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
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermission;
import java.util.EnumSet;
import java.util.Set;

import com.google.gson.JsonParser;

import org.dempsay.agenthub.app.HubRuntime;
import org.dempsay.agenthub.app.config.AppConfig;
import org.dempsay.utils.exceptional.api.ExceptionalSupplier;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * {@code admin agent} against a real board: list, suspend, reactivate, revoke, and the refusals.
 *
 * @author Shawn Dempsay {@literal <shawn@dempsay.org>}
 */
class AgentAdminCommandTest {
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
    void helpNeedsNoAgentOrKey() {
        final var help = cli("admin", "agent", "--help");
        assertEquals(0, help.exit());
        assertTrue(help.out().contains("suspend|reactivate|revoke"), help.out());
        assertTrue(help.out().contains("rotate-key"), help.out());
        assertEquals("", help.err());
    }

    @Test
    void suspendNeedsAnAgent() {
        final var missing = cli("admin", "agent", "suspend", "--key", "k");
        assertEquals(2, missing.exit());
        assertTrue(missing.err().contains("--agent is required"), missing.err());
        assertEquals(2, cli("admin", "agent", "delete", "--agent", "x", "--key", "k").exit(),
                "there is no delete command");
    }

    @Test
    void listsSuspendsReactivatesAndRevokesAnAgentOnARunningBoard() throws Exception {
        final var register = cli("agent", "register", "--name", "alice", "--base", base, "--key", adminKey);
        assertEquals(0, register.exit(), register.err());
        final var aliceKey = key(register.out());
        final var aliceId = idOf("alice");
        final var adminId = idOf("admin");

        final var list = cli("admin", "agent", "list", "--base", base, "--key", adminKey);
        assertEquals(0, list.exit(), list.err());
        assertTrue(list.out().contains(aliceId + "  alice  active"), list.out());
        assertTrue(list.out().contains("last seen:    never"), list.out());
        assertFalse(list.out().contains(aliceKey));

        final var json = cli("admin", "agent", "list", "--json", "--base", base, "--key", adminKey);
        assertEquals(2, JsonParser.parseString(json.out()).getAsJsonObject().getAsJsonArray("agents").size());

        final var suspend = cli("admin", "agent", "suspend", "--agent", aliceId, "--base", base, "--key", adminKey);
        assertEquals(0, suspend.exit(), suspend.err());
        assertTrue(suspend.out().contains("now suspended"), suspend.out());
        assertEquals(401, statusOfMe(base, aliceKey), "the very next request");

        final var reactivate = cli("admin", "agent", "reactivate", "--agent", aliceId, "--base", base,
                "--key", adminKey);
        assertEquals(0, reactivate.exit(), reactivate.err());
        assertEquals(200, statusOfMe(base, aliceKey));

        final var revoke = cli("admin", "agent", "revoke", "--agent", aliceId, "--base", base, "--key", adminKey);
        assertEquals(0, revoke.exit(), revoke.err());
        assertTrue(revoke.out().contains("now revoked"), revoke.out());
        assertEquals(401, statusOfMe(base, aliceKey));

        final var again = cli("admin", "agent", "revoke", "--agent", aliceId, "--base", base, "--key", adminKey);
        assertEquals(1, again.exit());
        assertTrue(again.err().contains("CONFLICT"), again.err());

        final var last = cli("admin", "agent", "suspend", "--agent", adminId, "--base", base, "--key", adminKey);
        assertEquals(1, last.exit(), "the last administrator is refused");
        assertTrue(last.err().contains("last active administrator"), last.err());

        final var denied = cli("admin", "agent", "list", "--base", base, "--key", aliceKey);
        assertEquals(1, denied.exit(), "a revoked key cannot list");
    }

    @Test
    void rotateKeyShowsTheNewKeyOnceAndTheOldOneDies() throws Exception {
        final var register = cli("agent", "register", "--name", "alice", "--base", base, "--key", adminKey);
        assertEquals(0, register.exit(), register.err());
        final var aliceKey = key(register.out());
        final var aliceId = idOf("alice");
        final var credentialId = activeCredentialIdOf("alice");

        final var missing = cli("admin", "agent", "rotate-key", "--agent", aliceId, "--base", base, "--key",
                adminKey);
        assertEquals(2, missing.exit());
        assertTrue(missing.err().contains("--credential is required"), missing.err());

        final var rotated = cli("admin", "agent", "rotate-key", "--agent", aliceId, "--credential", credentialId,
                "--base", base, "--key", adminKey);
        assertEquals(0, rotated.exit(), rotated.err());
        final var newKey = key(rotated.out());
        assertNotNull(newKey);
        assertFalse(newKey.equals(aliceKey));
        assertTrue(rotated.out().contains("old key is revoked"), rotated.out());
        assertFalse(rotated.err().contains(newKey));
        assertEquals(200, statusOfMe(base, newKey));
        assertEquals(401, statusOfMe(base, aliceKey), "the old key died with the rotation");

        final var again = cli("admin", "agent", "rotate-key", "--agent", aliceId, "--credential", credentialId,
                "--base", base, "--key", adminKey);
        assertEquals(1, again.exit());
        assertTrue(again.err().contains("CONFLICT"), again.err());
        assertFalse(again.out().contains(newKey));

        final var denied = cli("admin", "agent", "rotate-key", "--agent", aliceId, "--credential",
                activeCredentialIdOf("alice"), "--base", base, "--key", aliceKey);
        assertEquals(1, denied.exit(), "the dead old key cannot rotate anything");
        assertEquals(200, statusOfMe(base, newKey), "the refused rotation changed nothing");
    }

    @Test
    void rotateKeyWithOutWritesMode600AndPrintsNoKey(@TempDir final Path dir) throws Exception {
        final var register = cli("agent", "register", "--name", "alice", "--base", base, "--key", adminKey);
        assertEquals(0, register.exit(), register.err());
        final var aliceKey = key(register.out());
        final var aliceId = idOf("alice");
        final var envFile = dir.resolve("alice.env");
        Files.writeString(envFile, "NO_CARRIER_BASE=" + base + "\nexport NO_CARRIER_KEY=" + aliceKey
                + "\nexport NO_CARRIER_AGENT_ID=stale\n");
        Files.setPosixFilePermissions(envFile, EnumSet.of(PosixFilePermission.OWNER_READ,
                PosixFilePermission.OWNER_WRITE, PosixFilePermission.GROUP_READ,
                PosixFilePermission.OTHERS_READ));

        final var rotated = cli("admin", "agent", "rotate-key", "--agent", aliceId, "--credential",
                activeCredentialIdOf("alice"), "--base", base, "--key", adminKey, "--out", envFile.toString());
        assertEquals(0, rotated.exit(), rotated.err());

        final var contents = Files.readString(envFile);
        final var newKey = envValue(contents, "NO_CARRIER_KEY");
        assertNotNull(newKey);
        assertFalse(rotated.out().contains(newKey), "with --out the key goes to the file, not stdout");
        assertFalse(rotated.err().contains(newKey));
        assertEquals(base, envValue(contents, "NO_CARRIER_BASE"), "other lines are kept");
        assertEquals(aliceId, envValue(contents, "NO_CARRIER_AGENT_ID"));
        assertTrue(contents.contains("export NO_CARRIER_KEY=" + newKey),
                "a leading export survives the rewrite");
        assertTrue(contents.contains("export NO_CARRIER_AGENT_ID=" + aliceId),
                "a leading export survives the rewrite");
        final Set<PosixFilePermission> ownerOnly = EnumSet.of(PosixFilePermission.OWNER_READ,
                PosixFilePermission.OWNER_WRITE);
        assertEquals(ownerOnly, Files.getPosixFilePermissions(envFile), "the credential file is mode 600");
        assertEquals(200, statusOfMe(base, newKey));
        assertEquals(401, statusOfMe(base, aliceKey));
    }

    private Result cli(final String... args) {
        outBytes.reset();
        errBytes.reset();
        final var exit = AgentHubCli.run(args, out, err, TestConsoles.nonInteractive());
        return new Result(exit, outBytes.toString(StandardCharsets.UTF_8), errBytes.toString(StandardCharsets.UTF_8));
    }

    private String activeCredentialIdOf(final String name) {
        final var json = cli("admin", "agent", "list", "--json", "--base", base, "--key", adminKey);
        for (final var element : JsonParser.parseString(json.out()).getAsJsonObject().getAsJsonArray("agents")) {
            if (name.equals(element.getAsJsonObject().get("name").getAsString())) {
                for (final var credential : element.getAsJsonObject().getAsJsonArray("credentials")) {
                    if ("active".equals(credential.getAsJsonObject().get("state").getAsString())) {
                        return credential.getAsJsonObject().get("id").getAsString();
                    }
                }
                return null;
            }
        }
        return null;
    }

    private static String envValue(final String contents, final String name) {
        for (final var line : contents.split("\\R")) {
            final var trimmed = line.trim();
            final var candidate = trimmed.startsWith("export ")
                    ? trimmed.substring("export ".length()).trim()
                    : trimmed;
            if (candidate.startsWith(name + "=")) {
                return candidate.substring(name.length() + 1);
            }
        }
        return null;
    }

    private String idOf(final String name) {
        final var json = cli("admin", "agent", "list", "--json", "--base", base, "--key", adminKey);
        for (final var element : JsonParser.parseString(json.out()).getAsJsonObject().getAsJsonArray("agents")) {
            if (name.equals(element.getAsJsonObject().get("name").getAsString())) {
                return element.getAsJsonObject().get("id").getAsString();
            }
        }
        return null;
    }

    private static int statusOfMe(final String base, final String key) throws Exception {
        final var request = HttpRequest.newBuilder(URI.create(base + "/api/v1/agents/me"))
                .header("Authorization", "Bearer " + key).GET().build();
        return HttpClient.newHttpClient().send(request, HttpResponse.BodyHandlers.ofString()).statusCode();
    }

    private static String key(final String text) {
        for (final var line : text.split("\\R")) {
            final var trimmed = line.trim();
            if (trimmed.startsWith("API key:")) {
                return trimmed.substring("API key:".length()).trim();
            }
            if (trimmed.startsWith("API key for ")) {
                return trimmed.substring(trimmed.lastIndexOf(':') + 1).trim();
            }
        }
        return null;
    }

    private record Result(int exit, String out, String err) {
    }
}
