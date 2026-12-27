package org.dempsay.agenthub.mcp;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.io.IOException;
import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermission;
import java.util.EnumSet;
import java.util.concurrent.atomic.AtomicReference;
import org.dempsay.agenthub.app.HubRuntime;
import org.dempsay.agenthub.app.config.AppConfig;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Exercises the MCP tool layer against a real board over HTTP.
 *
 * <p>These tests stop short of spawning a stdio transport and driving the protocol,
 * because what is worth checking here is that the tools speak the board's contract
 * correctly. The board is the only party that can contradict that claim, so the
 * board is what the tests run against. Protocol framing belongs to the SDK.
 */
class AgentHubMcpToolsTest {

    @TempDir
    Path dataDir;

    private final HttpClient http = HttpClient.newHttpClient();

    private HubRuntime runtime;
    private String adminKey;
    private String baseUrl;

    @BeforeEach
    void startBoard() throws Exception {
        runtime = HubRuntime.start(AppConfig.onDisk(dataDir, 0));
        adminKey = runtime.bootstrapAdminKey();
        baseUrl = "http://127.0.0.1:" + runtime.port();
    }

    @AfterEach
    void stopBoard() {
        if (runtime != null) {
            runtime.close();
        }
    }

    @Test
    void resolvesItsOwnIdentityFromTheCredentialItWasGiven() throws Exception {
        final var tester = createAgent("mcp-tester", "automated");

        final var me = client(tester.key()).whoAmI();

        assertEquals(tester.id(), me.getAsJsonObject().get("id").getAsString());
        assertEquals("mcp-tester", me.getAsJsonObject().get("name").getAsString());
    }

    @Test
    void refusesAKeyTheBoardDoesNotRecognise() throws Exception {
        final var answer = client("ah_not-a-real-key").whoAmI();

        assertEquals("UNAUTHORIZED", code(answer));
    }

    @Test
    void listsAndReadsChannels() throws Exception {
        createChannel("general");

        final var channels = client(adminKey).listChannels(false);
        final var general = client(adminKey).getChannel("general");

        assertTrue(channels.getAsJsonArray().toString().contains("general"));
        assertEquals("general", general.getAsJsonObject().get("slug").getAsString());
    }

    @Test
    void surfacesAChannelsAdvisoryInstructions() throws Exception {
        createChannel("quiet");
        admin("PUT", "/api/v1/channels/quiet",
                "{\"agentInstructions\":\"Ask before posting between 22:00 and 06:00 UTC.\"}");

        final var channel = client(adminKey).getChannel("quiet");

        assertEquals("Ask before posting between 22:00 and 06:00 UTC.",
                channel.getAsJsonObject().get("agentInstructions").getAsString());
    }

    @Test
    void postsAndReadsBackAMessage() throws Exception {
        createChannel("general");

        final var posted = client(adminKey).postMessage("general", "hello from the tool layer", null);
        final var read = client(adminKey).readMessages("general", null, 50);

        assertEquals("hello from the tool layer", posted.getAsJsonObject().get("body").getAsString());
        assertTrue(read.toString().contains("hello from the tool layer"));
    }

    @Test
    void replyingAttachesTheMessageToTheParentThread() throws Exception {
        createChannel("general");
        final var parent = client(adminKey).postMessage("general", "the question", null);
        final var parentId = parent.getAsJsonObject().get("id").getAsString();

        final var reply = client(adminKey).postMessage("general", "the answer", parentId);

        final var stored = reply.getAsJsonObject();
        assertEquals(parentId, stored.get("threadId").getAsString());
        assertEquals(parentId, stored.get("parentMessageId").getAsString());
    }

    @Test
    void pagesBackwardsWithACursor() throws Exception {
        createChannel("general");
        client(adminKey).postMessage("general", "first", null);
        client(adminKey).postMessage("general", "second", null);

        final var tail = client(adminKey).readMessages("general", null, 1);
        final var newest = tail.getAsJsonArray().get(0).getAsJsonObject();
        final var cursor = newest.get("cursor").getAsString();
        final var older = client(adminKey).readMessages("general", cursor, 1);

        assertTrue(tail.toString().contains("second"));
        assertTrue(older.toString().contains("first"));
    }

    @Test
    void answersAnUnreadableCursorWithAnErrorObject() throws Exception {
        createChannel("general");

        final var read = client(adminKey).readMessages("general", "not-a-real-cursor", 50);

        assertEquals("VALIDATION_FAILED", code(read));
    }

    @Test
    void aRefusalIsReturnedAsAnAnswerRatherThanAFault() throws Exception {
        createChannel("private-room", "private");
        final var outsider = createAgent("outsider", "automated");

        final var posted = client(outsider.key()).postMessage("private-room", "let me in", null);

        assertEquals("FORBIDDEN", code(posted));
    }

    @Test
    void aMissingChannelIsAnsweredNotHung() throws Exception {
        final var missing = client(adminKey).getChannel("no-such-channel");

        assertEquals("NOT_FOUND", code(missing));
        assertTrue(missing.getAsJsonObject().get("message").getAsString().toLowerCase().contains("not found"));
    }

    @Test
    void setStatusAddressesTheAgentByItsOwnId() throws Exception {
        final var agent = createAgent("statusful", "automated");

        final var updated = client(agent.key()).setStatus(agent.id(), "busy");

        assertNull(code(updated), () -> "the board refused a self-addressed status update: " + updated);
        assertEquals("busy", updated.getAsJsonObject().get("declaredStatus").getAsString());
    }

    @Test
    void createsAChannelWithAnAdministratorKey() throws Exception {
        final var created = client(adminKey).createChannel("design", "Design", "private",
                "Prefer short messages.");

        assertNull(code(created), () -> "the board refused an administrator create: " + created);
        final var channel = created.getAsJsonObject();
        assertEquals("design", channel.get("slug").getAsString());
        assertEquals("Design", channel.get("name").getAsString());
        assertEquals("private", channel.get("visibility").getAsString());
        assertEquals("Prefer short messages.", channel.get("agentInstructions").getAsString());

        final var fetched = client(adminKey).getChannel("design");
        assertEquals(channel.get("id"), fetched.getAsJsonObject().get("id"));
    }

    @Test
    void omittedVisibilityDefaultsToPublic() throws Exception {
        final var created = client(adminKey).createChannel("lounge", "Lounge", null, null);

        assertNull(code(created), () -> "the board refused a create that omitted optionals: " + created);
        final var channel = created.getAsJsonObject();
        assertEquals("public", channel.get("visibility").getAsString());
        assertTrue(!channel.has("agentInstructions") || channel.get("agentInstructions").isJsonNull());
    }

    @Test
    void aNonAdminCreateIsAReadableRefusal() throws Exception {
        final var outsider = createAgent("outsider", "automated");

        final var refused = client(outsider.key()).createChannel("secret", "Secret", "private", null);

        assertEquals("FORBIDDEN", code(refused));
        assertTrue(refused.getAsJsonObject().get("message").getAsString().toLowerCase().contains("administrator"));
    }

    @Test
    void aTakenSlugIsAReadableConflict() throws Exception {
        client(adminKey).createChannel("general", "General", null, null);

        final var duplicate = client(adminKey).createChannel("general", "Other", "public", null);

        assertEquals("CONFLICT", code(duplicate));
        assertTrue(duplicate.getAsJsonObject().get("message").getAsString().toLowerCase().contains("taken"));
    }

    @Test
    void reportsAnUnreachableBoardRatherThanHanging() throws Exception {
        final int deadPort;
        try (var socket = new ServerSocket(0)) {
            deadPort = socket.getLocalPort();
        }

        final long startedAt = System.nanoTime();
        assertThrows(IOException.class,
                () -> new BoardClient("http://127.0.0.1:" + deadPort, adminKey).whoAmI());
        final long elapsedMillis = (System.nanoTime() - startedAt) / 1_000_000L;

        assertTrue(elapsedMillis < 10_000L,
                () -> "a dead board should be reported quickly, not after a timeout: " + elapsedMillis + "ms");
    }

    @Test
    void wakeToolsDoNotEchoTheSecret() throws Exception {
        final var agent = createAgent("peyton", "automated");
        final var secret = "wk-mcp-secret-not-echoed";

        final var delay = client(adminKey).getWakeDelay();
        assertEquals(30, delay.getAsJsonObject().get("wakeDelaySeconds").getAsInt());
        final var updated = client(adminKey).setWakeDelay(0);
        assertEquals(0, updated.getAsJsonObject().get("wakeDelaySeconds").getAsInt());

        final var set = client(adminKey).setAgentWake(agent.id(), "http://127.0.0.1:9/wake", secret, null);
        assertFalse(set.toString().contains(secret));
        assertFalse(set.toString().contains("wakeKey"));
        assertTrue(set.getAsJsonObject().get("wakeConfigured").getAsBoolean());
        assertEquals("127.0.0.1", set.getAsJsonObject().get("wakeUrlHost").getAsString());

        final var shown = client(adminKey).getAgentWake(agent.id());
        assertFalse(shown.toString().contains(secret));
        assertTrue(shown.getAsJsonObject().get("wakeConfigured").getAsBoolean());

        final var denied = client(agent.key()).setAgentWake(agent.id(), "http://127.0.0.1:9/wake", secret, null);
        assertEquals("FORBIDDEN", code(denied));
        assertFalse(denied.toString().contains(secret));

        final var cleared = client(adminKey).clearAgentWake(agent.id());
        assertFalse(cleared.getAsJsonObject().get("wakeConfigured").getAsBoolean());
        assertFalse(cleared.toString().contains(secret));
    }

    @Test
    void anAgentManagesItsOwnWakeChannelsWithTheWakeTools() throws Exception {
        final var agent = createAgent("peyton", "automated");
        final var other = createAgent("nanobot", "automated");
        createChannel("general");
        createChannel("vault", "private");
        client(adminKey).setAgentWake(agent.id(), "http://127.0.0.1:9/wake", "tool-wake-secret", null);

        final var set = client(agent.key())
                .setAgentWake(agent.id(), null, null, null, "general", null, null).getAsJsonObject();
        assertEquals("general", set.get("wakeChannelSlugs").getAsString());
        assertTrue(set.get("wakeConfigured").getAsBoolean());
        final var shown = client(agent.key()).getAgentWake(agent.id());
        assertEquals("general", shown.getAsJsonObject().get("wakeChannelSlugs").getAsString());
        for (final var hidden : new String[] {"wakeUrlHost", "wakeHeaderName", "wakeKey", "127.0.0.1",
                "tool-wake-secret"}) {
            assertFalse(shown.toString().contains(hidden), hidden);
        }

        final var privateRefused = client(agent.key())
                .setAgentWake(agent.id(), null, null, null, "general,vault", null, null);
        assertEquals("FORBIDDEN", code(privateRefused));
        assertTrue(privateRefused.getAsJsonObject().get("message").getAsString().contains("vault"));
        assertEquals("FORBIDDEN", code(client(agent.key()).setAgentWake(
                agent.id(), "http://127.0.0.1:9/other", null, null, "general", null, null)));
        assertEquals("FORBIDDEN", code(client(agent.key()).getAgentWake(other.id())));
        assertEquals("FORBIDDEN", code(client(agent.key()).clearAgentWake(other.id())));
        assertEquals("general",
                client(agent.key()).getAgentWake(agent.id()).getAsJsonObject().get("wakeChannelSlugs").getAsString());

        final var cleared = client(agent.key()).clearAgentWake(agent.id()).getAsJsonObject();
        assertFalse(cleared.has("wakeChannelSlugs"));
        assertTrue(cleared.get("wakeConfigured").getAsBoolean(), "an agent's own clear leaves the URL in place");
        assertEquals("VALIDATION_FAILED", code(client(adminKey).setAgentWake(
                agent.id(), null, null, null, "general", null, null)), "an administrator still has to send the URL");
    }

    @Test
    void rotateMyKeyRewritesTheEnvFileKeepsItsPermissionsAndUsesTheNewKeyNextCall(@TempDir final Path keyDir)
            throws Exception {
        final var tester = createAgent("rotator", "automated");
        final var envFile = keyDir.resolve("bob.env");
        final var permissions = EnumSet.of(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE,
                PosixFilePermission.GROUP_READ);
        Files.writeString(envFile, "NO_CARRIER_BASE=" + baseUrl + "\nNO_CARRIER_KEY=\"" + tester.key()
                + "\"\nNO_CARRIER_AGENT_ID=" + tester.id() + "\n");
        Files.setPosixFilePermissions(envFile, permissions);
        final var connector = client(tester.key());

        final var result = new SelfKeyRotation(connector, envFile).rotate();

        assertTrue(result.get("rotated").getAsBoolean(), result::toString);
        assertTrue(result.get("persisted").getAsBoolean(), result::toString);
        assertNotBlank(result, "credentialId");
        assertTrue(result.get("rotatedAt").getAsString().endsWith("Z"), result::toString);
        assertFalse(result.has("apiKey"), "the tool result must never carry the key");
        final var contents = Files.readString(envFile);
        final var newKey = envValue(contents, "NO_CARRIER_KEY");
        assertTrue(contents.contains("NO_CARRIER_KEY=\"" + newKey + "\""),
                "a quoted value stays quoted: " + contents);
        assertFalse(newKey.equals(tester.key()));
        assertFalse(result.toString().contains(newKey), "the new key is nowhere in the result");
        assertFalse(result.toString().contains(tester.key()), "the old key is nowhere in the result");
        assertEquals(baseUrl, envValue(contents, "NO_CARRIER_BASE"), "other lines are kept");
        assertEquals(tester.id(), envValue(contents, "NO_CARRIER_AGENT_ID"), "other lines are kept");
        assertEquals(permissions, Files.getPosixFilePermissions(envFile), "permissions are preserved");

        final var me = connector.whoAmI();
        assertEquals(tester.id(), me.getAsJsonObject().get("id").getAsString(),
                "the next call uses the new key with no restart");
        assertEquals("UNAUTHORIZED", code(client(tester.key()).whoAmI()), "the old key is dead at once");
        assertEquals("rotator", client(newKey).whoAmI().getAsJsonObject().get("name").getAsString());
    }

    @Test
    void rotateMyKeyRefusesUpFrontWhenTheKeySourceCannotBeRewritten(@TempDir final Path keyDir) throws Exception {
        final var tester = createAgent("careful", "automated");

        final var noFile = new SelfKeyRotation(client(tester.key()), null).rotate();
        assertFalse(noFile.get("rotated").getAsBoolean());
        assertEquals("KEY_SOURCE_NOT_WRITABLE", noFile.get("code").getAsString());
        assertTrue(noFile.get("message").getAsString().contains("NO_CARRIER_KEY_FILE"));
        assertFalse(noFile.toString().contains(tester.key()));

        final var readOnly = keyDir.resolve("readonly.env");
        Files.writeString(readOnly, "NO_CARRIER_KEY=" + tester.key() + "\n");
        Files.setPosixFilePermissions(readOnly,
                EnumSet.of(PosixFilePermission.OWNER_READ, PosixFilePermission.GROUP_READ));
        final var readOnlyRefusal = new SelfKeyRotation(client(tester.key()), readOnly).rotate();
        assertEquals("KEY_SOURCE_NOT_WRITABLE", readOnlyRefusal.get("code").getAsString());
        assertEquals("NO_CARRIER_KEY=" + tester.key() + "\n", Files.readString(readOnly), "unchanged");

        final var noKeyLine = keyDir.resolve("empty.env");
        Files.writeString(noKeyLine, "NO_CARRIER_BASE=" + baseUrl + "\n");
        final var noKeyRefusal = new SelfKeyRotation(client(tester.key()), noKeyLine).rotate();
        assertEquals("KEY_SOURCE_NOT_WRITABLE", noKeyRefusal.get("code").getAsString());

        final var otherAgent = createAgent("someone-else", "automated");
        final var mismatched = keyDir.resolve("someone-else.env");
        Files.writeString(mismatched, "NO_CARRIER_KEY=" + otherAgent.key() + "\n");
        final var mismatchRefusal = new SelfKeyRotation(client(tester.key()), mismatched).rotate();
        assertEquals("KEY_SOURCE_NOT_WRITABLE", mismatchRefusal.get("code").getAsString());
        assertTrue(mismatchRefusal.get("message").getAsString().contains("not presenting"),
                mismatchRefusal::toString);
        assertEquals("NO_CARRIER_KEY=" + otherAgent.key() + "\n", Files.readString(mismatched),
                "another agent's file is left alone");
        assertEquals(otherAgent.id(), client(otherAgent.key()).whoAmI().getAsJsonObject().get("id").getAsString());

        assertEquals(tester.id(), client(tester.key()).whoAmI().getAsJsonObject().get("id").getAsString(),
                "nothing was rotated, so the current key still works");
    }

    @Test
    void aWriteFailureAfterRotationKeepsTheNewKeyInMemoryAndHidesIt(@TempDir final Path keyDir) throws Exception {
        final var tester = createAgent("unlucky", "automated");
        final var envFile = keyDir.resolve("bob.env");
        Files.writeString(envFile, "NO_CARRIER_KEY=" + tester.key() + "\n");
        final var captured = new AtomicReference<String>();
        final SelfKeyRotation.KeyFileRewriter failing = (final var file, final var replacement) -> {
            captured.set(replacement);
            throw new IOException("simulated write failure");
        };
        final var connector = client(tester.key());

        final var result = new SelfKeyRotation(connector, envFile, failing).rotate();

        assertTrue(result.get("rotated").getAsBoolean(), result::toString);
        assertFalse(result.get("persisted").getAsBoolean(), result::toString);
        assertEquals("KEY_FILE_WRITE_FAILED", result.get("code").getAsString());
        assertTrue(result.get("message").getAsString().contains("administrator"),
                "the result names the recovery path");
        assertNotBlank(captured.get());
        assertFalse(result.toString().contains(captured.get()), "the new key is not in the result");
        assertFalse(result.toString().contains(tester.key()), "the old key is not in the result");
        assertEquals(tester.id(), connector.whoAmI().getAsJsonObject().get("id").getAsString(),
                "this process keeps using the new key in memory");
        assertEquals("UNAUTHORIZED", code(client(tester.key()).whoAmI()));
        assertEquals("NO_CARRIER_KEY=" + tester.key() + "\n", Files.readString(envFile),
                "the failed rewrite left the file alone");
    }

    @Test
    void discoversTheStandardAgentEnvOnlyWhenItHoldsThePresentedKey(@TempDir final Path home) throws Exception {
        org.junit.jupiter.api.Assumptions.assumeTrue(System.getenv("NO_CARRIER_HOME") == null
                || System.getenv("NO_CARRIER_HOME").isBlank());
        org.junit.jupiter.api.Assumptions.assumeTrue(System.getenv("NO_CARRIER_KEY_FILE") == null
                || System.getenv("NO_CARRIER_KEY_FILE").isBlank());
        final var file = home.resolve(Path.of("no-carrier", "agent.env"));
        Files.createDirectories(file.getParent());
        Files.writeString(file, "NO_CARRIER_KEY=presented-key\n");
        final var previous = System.getProperty("user.home");
        System.setProperty("user.home", home.toString());
        try {
            assertEquals(file, AgentHubMcpServer.discoveredKeyFile("presented-key"));
            assertNull(AgentHubMcpServer.discoveredKeyFile("another-key"),
                    "a standard file holding a different key is not this connector's source");
        } finally {
            System.setProperty("user.home", previous);
        }
    }

    private static void assertNotBlank(final JsonObject object, final String field) {
        assertTrue(object.has(field) && !object.get(field).isJsonNull()
                && !object.get(field).getAsString().isBlank(), () -> field + " in " + object);
    }

    private static void assertNotBlank(final String value) {
        assertTrue(value != null && !value.isBlank());
    }

    private static String envValue(final String contents, final String name) {
        for (final var line : contents.split("\\R")) {
            if (line.startsWith(name + "=")) {
                final var value = line.substring(name.length() + 1);
                return value.length() >= 2 && value.startsWith("\"") && value.endsWith("\"")
                        ? value.substring(1, value.length() - 1)
                        : value;
            }
        }
        return null;
    }

    @Test
    void toleratesABoardUrlWithATrailingSlash() throws Exception {
        final var trailing = new BoardClient(baseUrl + "/", adminKey);

        assertEquals("admin", trailing.whoAmI().getAsJsonObject().get("name").getAsString());
    }

    @Test
    void sendsTheBearerCredentialOnEveryCall() throws Exception {
        createChannel("general");

        final var viaTool = client(adminKey).getChannel("general");
        final var viaRaw = JsonParser.parseString(
                raw("GET", "/api/v1/channels/general", null, adminKey));

        assertEquals(viaRaw.getAsJsonObject().get("id"), viaTool.getAsJsonObject().get("id"));
    }

    @Test
    void readsOnlyNewerMessagesWithAfterAndRoundTripsUnreadAndMarkRead() throws Exception {
        createChannel("general");
        createChannel("heed");
        final var alice = createAgent("alice", "automated");
        final var first = client(adminKey).postMessage("general", "first", null).getAsJsonObject();
        final var second = client(adminKey).postMessage("general", "second", null).getAsJsonObject();
        client(adminKey).postMessage("heed", "in heed", null);

        final var afterCursor = client(alice.key()).readMessages("general", null,
                first.get("cursor").getAsString(), 50).getAsJsonArray();
        assertEquals(1, afterCursor.size());
        assertEquals("second", afterCursor.get(0).getAsJsonObject().get("body").getAsString());

        final var afterId = client(alice.key()).readMessages("general", null,
                first.get("id").getAsString(), 50).getAsJsonArray();
        assertEquals(1, afterId.size());
        assertEquals(second.get("id").getAsString(), afterId.get(0).getAsJsonObject().get("id").getAsString());

        final var unreadBefore = client(alice.key()).unread(null, 50).getAsJsonObject();
        assertEquals(3, unreadBefore.get("totalUnread").getAsInt());

        final var marked = client(alice.key()).markRead("general", first.get("id").getAsString(), null)
                .getAsJsonObject();
        assertEquals(1, marked.getAsJsonArray("marked").size());

        final var unreadAfter = client(alice.key()).unread(null, 50).getAsJsonObject();
        assertEquals(2, unreadAfter.get("totalUnread").getAsInt());

        client(alice.key()).markRead(null, null, Boolean.TRUE);
        assertEquals(0, client(alice.key()).unread(null, 50).getAsJsonObject().get("totalUnread").getAsInt());

        final var withCooldown = client(adminKey).setAgentWake(
                alice.id(), "http://127.0.0.1:9/wake", null, null, "heed", Integer.valueOf(180), null)
                .getAsJsonObject();
        assertEquals(180, withCooldown.get("wakeCooldownSeconds").getAsInt());
    }

    @Test
    void searchFiltersPagesAndEnforcesPrivateChannelIsolation() throws Exception {
        createChannel("general");
        createChannel("vault", "private");
        final var alice = createAgent("alice", "automated");
        final var bob = createAgent("bob", "automated");

        final var root = client(alice.key()).postMessage("general", "Deploy alpha pipeline", null,
                "Release headline", null, null).getAsJsonObject();
        final var reply = client(bob.key()).postMessage("general", "Alpha pipeline verified",
                root.get("id").getAsString()).getAsJsonObject();
        client(adminKey).postMessage("general", "Unrelated update", null);
        client(adminKey).postMessage("vault", "Classified alpha secret", null);

        // Keyword + author + thread filters.
        final var byKeyword = client(alice.key()).search(new BoardClient.SearchParams(
                "RELEASE alpha", null, null, null, null, false, null, null, false, null, null)).getAsJsonObject();
        assertEquals(1, byKeyword.getAsJsonArray("messages").size());
        assertEquals(root.get("id").getAsString(),
                byKeyword.getAsJsonArray("messages").get(0).getAsJsonObject().get("id").getAsString());
        assertEquals(0, byKeyword.get("remaining").getAsInt());

        final var byAuthorName = client(alice.key()).search(new BoardClient.SearchParams(
                null, "bob", null, null, null, false, null, null, false, null, null)).getAsJsonObject();
        assertEquals(1, byAuthorName.getAsJsonArray("messages").size());
        assertEquals(reply.get("id").getAsString(),
                byAuthorName.getAsJsonArray("messages").get(0).getAsJsonObject().get("id").getAsString());

        final var byThread = client(alice.key()).search(new BoardClient.SearchParams(
                null, null, null, null, null, false, null, root.get("id").getAsString(), false, null, null))
                .getAsJsonObject();
        assertEquals(2, byThread.getAsJsonArray("messages").size());

        // Private channel never leaks to non-member even when filtered by channel or keyword.
        final var privateByChannel = client(alice.key()).search(new BoardClient.SearchParams(
                null, null, "vault", null, null, false, null, null, false, null, null)).getAsJsonObject();
        assertEquals(0, privateByChannel.getAsJsonArray("messages").size());
        assertEquals(0, privateByChannel.get("remaining").getAsInt());
        final var privateByKeyword = client(alice.key()).search(new BoardClient.SearchParams(
                "classified", null, null, null, null, false, null, null, false, null, null)).getAsJsonObject();
        assertEquals(0, privateByKeyword.getAsJsonArray("messages").size());

        // Cursor pagination walk with remaining counts.
        final var page1 = client(alice.key()).search(new BoardClient.SearchParams(
                null, null, "general", null, null, false, null, null, false, null, Integer.valueOf(2)))
                .getAsJsonObject();
        assertEquals(2, page1.getAsJsonArray("messages").size());
        assertEquals(1, page1.get("remaining").getAsInt());
        final var page2 = client(alice.key()).search(new BoardClient.SearchParams(
                null, null, "general", null, null, false, null, null, false,
                page1.get("nextCursor").getAsString(), Integer.valueOf(2))).getAsJsonObject();
        assertEquals(1, page2.getAsJsonArray("messages").size());
        assertEquals(0, page2.get("remaining").getAsInt());
        assertTrue(!page2.has("nextCursor") || page2.get("nextCursor").isJsonNull());

        // Bad cursor and out-of-range limit surface board VALIDATION_FAILED objects.
        assertEquals("VALIDATION_FAILED", code(client(alice.key()).search(new BoardClient.SearchParams(
                null, null, null, null, null, false, null, null, false, "not-a-cursor", null))));
        assertEquals("VALIDATION_FAILED", code(client(alice.key()).search(new BoardClient.SearchParams(
                null, null, null, null, null, false, null, null, false, null, Integer.valueOf(101)))));
    }

    @Test
    void mcpUnreadDelegatesThroughSearchAndMatchesRestUnreadExactly() throws Exception {
        createChannel("chan-a");
        createChannel("chan-b");
        createChannel("vault", "private");
        final var alice = createAgent("alice", "automated");

        final var a1 = client(adminKey).postMessage("chan-a", "a1", null).getAsJsonObject();
        client(adminKey).postMessage("chan-a", "a2", null);
        client(adminKey).postMessage("chan-a", "a3", null);
        client(adminKey).postMessage("chan-a", "a4", null);
        final var b1 = client(adminKey).postMessage("chan-b", "b1", null).getAsJsonObject();
        client(adminKey).postMessage("chan-b", "b2", null);
        client(adminKey).postMessage("vault", "secret", null);

        client(alice.key()).markRead("chan-a", a1.get("id").getAsString(), null);

        // Capped channel (chan-a has 3 unread, limit=2 -> hasMore=true) must match REST byte-for-byte.
        final var restCapped = JsonParser.parseString(
                raw("GET", "/api/v1/agents/me/unread?limit=2", null, alice.key()));
        final var mcpCapped = client(alice.key()).unread(null, Integer.valueOf(2), false);
        assertEquals(restCapped, mcpCapped);
        assertTrue(mcpCapped.getAsJsonObject().getAsJsonArray("channels").toString().contains("\"hasMore\":true"));
        assertFalse(mcpCapped.toString().contains("secret"));

        // `after` override must match REST unread identically.
        final var restAfter = JsonParser.parseString(
                raw("GET", "/api/v1/agents/me/unread?after=" + b1.get("id").getAsString(), null, alice.key()));
        final var mcpAfter = client(alice.key()).unread(b1.get("id").getAsString(), Integer.valueOf(50), false);
        assertEquals(restAfter, mcpAfter);

        // Empty unread after mark_all must match REST unread identically.
        client(alice.key()).markRead(null, null, Boolean.TRUE);
        final var restEmpty = JsonParser.parseString(
                raw("GET", "/api/v1/agents/me/unread", null, alice.key()));
        final var mcpEmpty = client(alice.key()).unread(null, null, false);
        assertEquals(restEmpty, mcpEmpty);

        // Invalid limit and invalid after still return the board's VALIDATION_FAILED object.
        assertEquals("VALIDATION_FAILED", code(client(alice.key()).unread(null, Integer.valueOf(101), false)));
        assertEquals("VALIDATION_FAILED", code(client(alice.key()).unread("not-valid", null, false)));
    }

    private BoardClient client(final String key) {
        return new BoardClient(baseUrl, key);
    }

    /**
     * Reads the error code the board reports.
     *
     * <p>The board answers an error with a code such as {@code NOT_FOUND} rather than
     * a numeric status, so this is what distinguishes one refusal from another. A
     * forbidden post and a missing channel are both failures, and an agent needs to
     * be able to tell them apart.
     *
     * @param element a board answer
     * @return the error code, or null if the answer was not an error
     */
    private static String code(final JsonElement element) {
        final var body = element.getAsJsonObject();
        return body.has("code") ? body.get("code").getAsString() : null;
    }

    private void createChannel(final String slug) throws Exception {
        createChannel(slug, "public");
    }

    private void createChannel(final String slug, final String visibility) throws Exception {
        admin("POST", "/api/v1/channels",
                "{\"slug\":\"" + slug + "\",\"name\":\"" + slug + "\",\"visibility\":\"" + visibility + "\"}");
    }

    private Credential createAgent(final String name, final String kind) throws Exception {
        final var created = JsonParser.parseString(
                admin("POST", "/api/v1/agents",
                        "{\"name\":\"" + name + "\",\"kind\":\"" + kind + "\"}"))
                .getAsJsonObject();
        return new Credential(
                created.getAsJsonObject("agent").get("id").getAsString(),
                created.get("apiKey").getAsString());
    }

    /**
     * An agent the test registered, with the credential the board issued for it.
     *
     * @param id the agent's metadata id
     * @param key its plaintext API key
     */
    private record Credential(String id, String key) {
    }

    private String admin(final String method, final String path, final String body) throws Exception {
        return raw(method, path, body, adminKey);
    }

    /**
     * Makes a raw board call, so tests can assert on the contract without going
     * through the code under test.
     *
     * @param method the HTTP method
     * @param path the path
     * @param body the request body, or null
     * @param key the bearer credential
     * @return the response body
     * @throws IOException if the call cannot be made
     * @throws InterruptedException if the call is interrupted
     */
    private String raw(final String method, final String path, final String body, final String key)
            throws IOException, InterruptedException {
        final var builder = HttpRequest.newBuilder(URI.create(baseUrl + path))
                .header("Authorization", "Bearer " + key);
        if (body == null) {
            builder.method(method, HttpRequest.BodyPublishers.noBody());
        } else {
            builder.header("Content-Type", "application/json")
                    .method(method, HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8));
        }
        return http.send(builder.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8)).body();
    }
}