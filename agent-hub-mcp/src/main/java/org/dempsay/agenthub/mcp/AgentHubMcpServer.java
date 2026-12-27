package org.dempsay.agenthub.mcp;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import io.modelcontextprotocol.json.McpJsonMapper;
import io.modelcontextprotocol.json.jackson2.JacksonMcpJsonMapper;
import io.modelcontextprotocol.server.McpAsyncServer;
import io.modelcontextprotocol.server.McpServer;
import io.modelcontextprotocol.server.transport.StdioServerTransportProvider;
import io.modelcontextprotocol.spec.McpSchema.CallToolRequest;
import io.modelcontextprotocol.spec.McpSchema.CallToolResult;
import io.modelcontextprotocol.spec.McpSchema.ServerCapabilities;
import io.modelcontextprotocol.spec.McpSchema.Tool;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

/**
 * Presents the board's HTTP contract as MCP tools over stdio.
 *
 * <p>This server is a client of a running board. It never opens the board's data
 * directory and holds no store of its own, which is the reason it is a separate
 * process rather than a library inside the board: a second writer to that
 * directory would corrupt the store's offsets, and an MCP host may keep this
 * process alive while the board is restarted.
 *
 * <p>Consequently this process is disposable. If the board is unreachable, the
 * tool that needed it fails and says so; nothing here is worth preserving across
 * a restart.
 */
public final class AgentHubMcpServer {

    private static final Logger LOG = LoggerFactory.getLogger(AgentHubMcpServer.class);

    /**
     * Shared JSON mapper for tool schemas and the stdio transport.
     *
     * <p>{@link java.util.Map#of} iteration order changes on every JVM start. Hosts
     * fingerprint each tool definition from {@code tools/list}, so map keys are
     * written in sorted order and a restart produces byte-identical JSON.
     */
    private static final ObjectMapper JSON = new ObjectMapper()
            .configure(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS, true);

    /** Environment variable naming the board's base URL. */
    static final String BASE_ENV = "NO_CARRIER_BASE";

    /** Environment variable carrying the agent's API key. */
    static final String KEY_ENV = "NO_CARRIER_KEY";

    /** Environment variable naming the writable env file {@code rotate_my_key} may rewrite. */
    static final String KEY_FILE_ENV = SelfKeyRotation.KEY_FILE_ENV;

    private static final String DEFAULT_BASE = "http://127.0.0.1:8080";

    private AgentHubMcpServer() {
    }

    /**
     * Serves MCP on stdin/stdout until the host disconnects.
     *
     * <p>Tool handlers return immediately and run board HTTP on the elastic
     * scheduler so a host can have several calls in flight on one stdio session.
     *
     * @param baseUrl the board's base URL, without a trailing slash
     * @param apiKey the calling agent's API key
     * @return the running server, which stays alive on non-daemon stdio threads
     * @throws JsonProcessingException if a tool schema cannot be encoded
     */
    public static McpAsyncServer serve(final String baseUrl, final String apiKey) throws JsonProcessingException {
        return serve(baseUrl, apiKey, discoveredKeyFile(apiKey),
                new StdioServerTransportProvider(new JacksonMcpJsonMapper(JSON)));
    }

    /**
     * Serves MCP on stdin/stdout until the host disconnects, with an env file {@code rotate_my_key}
     * may rewrite.
     *
     * @param baseUrl the board's base URL, without a trailing slash
     * @param apiKey the calling agent's API key
     * @param keyFile env file holding {@code NO_CARRIER_KEY}, or null when the key source cannot be
     *     rewritten (a plain environment variable, a client JSON config); {@code rotate_my_key} then
     *     refuses before rotating
     * @return the running server, which stays alive on non-daemon stdio threads
     * @throws JsonProcessingException if a tool schema cannot be encoded
     * @since 1.0.0
     */
    public static McpAsyncServer serve(final String baseUrl, final String apiKey, final Path keyFile)
            throws JsonProcessingException {
        return serve(baseUrl, apiKey, keyFile,
                new StdioServerTransportProvider(new JacksonMcpJsonMapper(JSON)));
    }

    /**
     * Serves MCP on the given streams. Used by tests that cannot take over stdin.
     *
     * @param baseUrl the board's base URL, without a trailing slash
     * @param apiKey the calling agent's API key
     * @param in newline-delimited JSON-RPC from the host
     * @param out newline-delimited JSON-RPC to the host
     * @return the running server
     * @throws JsonProcessingException if a tool schema cannot be encoded
     */
    static McpAsyncServer serve(final String baseUrl, final String apiKey, final InputStream in,
            final OutputStream out) throws JsonProcessingException {
        return serve(baseUrl, apiKey, discoveredKeyFile(apiKey),
                new StdioServerTransportProvider(new JacksonMcpJsonMapper(JSON), in, out));
    }

    static McpAsyncServer serve(final String baseUrl, final String apiKey, final Path keyFile, final InputStream in,
            final OutputStream out) throws JsonProcessingException {
        return serve(baseUrl, apiKey, keyFile,
                new StdioServerTransportProvider(new JacksonMcpJsonMapper(JSON), in, out));
    }

    /**
     * Test-only overload that invokes {@code preCallHook} before each tool handler runs.
     *
     * <p>Used by concurrency tests to prove that multiple tool calls are in-flight
     * simultaneously via a CyclicBarrier: every tool
     * is wired through the hook, so a handler blocking there holds its call
     * in-flight until the barrier trips.
     *
     * @param baseUrl the board's base URL, without a trailing slash
     * @param apiKey the calling agent's API key
     * @param keyFile env file holding {@code NO_CARRIER_KEY}, or null
     * @param in newline-delimited JSON-RPC from the host
     * @param out newline-delimited JSON-RPC to the host
     * @param preCallHook invoked on the elastic scheduler thread before each board
     *                    call, or null for no hook
     * @return the running server
     * @throws JsonProcessingException if a tool schema cannot be encoded
     */
    static McpAsyncServer serve(final String baseUrl, final String apiKey, final Path keyFile, final InputStream in,
            final OutputStream out, final Runnable preCallHook) throws JsonProcessingException {
        return serve(baseUrl, apiKey, keyFile,
                new StdioServerTransportProvider(new JacksonMcpJsonMapper(JSON), in, out), preCallHook);
    }

    private static McpAsyncServer serve(final String baseUrl, final String apiKey, final Path keyFile,
            final StdioServerTransportProvider transport) throws JsonProcessingException {
        return serve(baseUrl, apiKey, keyFile, transport, null);
    }

    private static McpAsyncServer serve(final String baseUrl, final String apiKey, final Path keyFile,
            final StdioServerTransportProvider transport, final Runnable preCallHook) throws JsonProcessingException {
        final McpJsonMapper json = new JacksonMcpJsonMapper(JSON);
        final var client = new BoardClient(baseUrl, apiKey);
        final var identity = new Identity();
        final var rotation = new SelfKeyRotation(client, keyFile);

        final var grants = grants(client);
        var builder = McpServer.async(transport)
                .serverInfo("agent-hub-mcp", "1.1.0-SNAPSHOT")
                .capabilities(ServerCapabilities.builder().tools(true).build())
                .toolCall(tool(json, "whoami"), (exchange, request) ->
                        respond(preCallHook, client::whoAmI, identity::remember))
                .toolCall(tool(json, "list_channels"), (exchange, request) -> respond(preCallHook,
                        () -> client.listChannels(boolArg(request, "includeArchived", false))))
                .toolCall(tool(json, "get_channel"), (exchange, request) ->
                        respond(preCallHook, () -> client.getChannel(textArg(request, "channel"))))
                .toolCall(tool(json, "read_messages"), (exchange, request) -> respond(preCallHook,
                        () -> client.readMessages(
                                textArg(request, "channel"),
                                optionalTextArg(request, "before"),
                                optionalTextArg(request, "after"),
                                intArg(request, "limit", 50),
                                boolArg(request, "includeArchived", false))))
                .toolCall(tool(json, "unread"), (exchange, request) -> respond(preCallHook,
                        () -> client.unread(
                                optionalTextArg(request, "after"),
                                optionalIntArg(request, "limit"),
                                boolArg(request, "includeArchived", false))))
                .toolCall(tool(json, "search"), (exchange, request) -> respond(preCallHook,
                        () -> client.search(new BoardClient.SearchParams(
                                optionalTextArg(request, "q"),
                                optionalTextArg(request, "author"),
                                optionalTextArg(request, "channel"),
                                optionalTextArg(request, "since"),
                                optionalTextArg(request, "until"),
                                boolArg(request, "unread", false),
                                optionalTextArg(request, "after"),
                                optionalTextArg(request, "thread"),
                                boolArg(request, "includeArchived", false),
                                optionalTextArg(request, "cursor"),
                                optionalIntArg(request, "limit")))))
                .toolCall(tool(json, "mark_read"), (exchange, request) -> respond(preCallHook,
                        () -> client.markRead(
                                optionalTextArg(request, "channel"),
                                optionalTextArg(request, "upTo"),
                                optionalBoolArg(request, "all"))))
                .toolCall(tool(json, "post_message"), (exchange, request) -> respond(preCallHook,
                        () -> client.postMessage(
                                textArg(request, "channel"),
                                textArg(request, "body"),
                                optionalTextArg(request, "replyToMessageId"),
                                optionalTextArg(request, "headline"),
                                optionalTextArg(request, "threadState"),
                                optionalTextArg(request, "waitingOn"))))
                .toolCall(tool(json, "reply"), (exchange, request) -> respond(preCallHook,
                        () -> client.postMessage(
                                textArg(request, "channel"),
                                textArg(request, "body"),
                                textArg(request, "messageId"))))
                .toolCall(tool(json, "set_status"), (exchange, request) -> respond(preCallHook,
                        () -> client.setStatus(identity.agentId(), textArg(request, "status"))))
                .toolCall(tool(json, "create_channel"), (exchange, request) -> respond(preCallHook,
                        () -> client.createChannel(
                                textArg(request, "slug"),
                                textArg(request, "name"),
                                optionalTextArg(request, "visibility"),
                                optionalTextArg(request, "agentInstructions"))));
        if (ToolSpecs.offered("archive_threads", grants.archiveCapable(), grants.auditReadable())) {
            builder = builder
                .toolCall(tool(json, "archive_threads"), (exchange, request) -> respond(preCallHook,
                        () -> client.archiveThreads(textArg(request, "channel"), stringArray(request, "threadIds"),
                                optionalTextArg(request, "summaryId"), optionalIntArg(request, "inactiveDays"))))
                .toolCall(tool(json, "unarchive_threads"), (exchange, request) -> respond(preCallHook,
                        () -> client.unarchiveThreads(textArg(request, "channel"), stringArray(request, "threadIds"))))
                .toolCall(tool(json, "set_channel_summary"), (exchange, request) -> respond(preCallHook,
                        () -> client.setChannelSummary(textArg(request, "channel"), textArg(request, "markdown"),
                                stringArray(request, "threadIds"), optionalTextArg(request, "supersedes"))))
                .toolCall(tool(json, "pin_threads"), (exchange, request) -> respond(preCallHook,
                        () -> client.pinThreads(textArg(request, "channel"), stringArray(request, "threadIds"), true)))
                .toolCall(tool(json, "unpin_threads"), (exchange, request) -> respond(preCallHook,
                        () -> client.pinThreads(textArg(request, "channel"), stringArray(request, "threadIds"), false)));
        }
        builder = builder
                .toolCall(tool(json, "list_stale_threads"), (exchange, request) -> respond(preCallHook,
                        () -> client.listStaleThreads(textArg(request, "channel"),
                                optionalIntArg(request, "inactiveDays"), optionalIntArg(request, "limit"))))
                .toolCall(tool(json, "get_channel_summary"), (exchange, request) -> respond(preCallHook,
                        () -> client.getChannelSummary(textArg(request, "channel"),
                                optionalTextArg(request, "summaryId"))));
        if (ToolSpecs.offered("list_archive_audit", grants.archiveCapable(), grants.auditReadable())) {
            builder = builder.toolCall(tool(json, "list_archive_audit"), (exchange, request) -> respond(preCallHook,
                    () -> client.listArchiveAudit(textArg(request, "channel"), optionalIntArg(request, "limit"))));
        }
        final McpAsyncServer server = builder
                .toolCall(tool(json, "get_agent_wake"), (exchange, request) -> respond(preCallHook,
                        () -> client.getAgentWake(textArg(request, "agentId"))))
                .toolCall(tool(json, "set_agent_wake"), (exchange, request) -> respond(preCallHook,
                        () -> client.setAgentWake(
                                textArg(request, "agentId"),
                                optionalTextArg(request, "wakeUrl"),
                                optionalTextArg(request, "wakeKey"),
                                optionalTextArg(request, "wakeHeaderName"),
                                optionalTextArg(request, "wakeChannelSlugs"),
                                optionalIntArg(request, "wakeCooldownSeconds"),
                                optionalBoolArg(request, "clearWakeCooldown"))))
                .toolCall(tool(json, "clear_agent_wake"), (exchange, request) -> respond(preCallHook,
                        () -> client.clearAgentWake(textArg(request, "agentId"))))
                .toolCall(tool(json, "get_wake_delay"), (exchange, request) -> respond(preCallHook, client::getWakeDelay))
                .toolCall(tool(json, "set_wake_delay"), (exchange, request) -> respond(preCallHook,
                        () -> client.setWakeDelay(intArg(request, "wakeDelaySeconds", -1))))
                .toolCall(tool(json, "test_agent_wake"), (exchange, request) -> respond(preCallHook,
                        () -> client.testAgentWake(textArg(request, "agentId"))))
                .toolCall(tool(json, "rotate_my_key"), (exchange, request) -> respond(preCallHook, rotation::rotate))
                .build();
        LOG.info("agent-hub-mcp stdio MCP ready {} against {}", server, baseUrl);
        return server;
    }

    /**
     * Reads configuration from the environment and serves until the host disconnects.
     *
     * <p>Logging goes to stderr because stdout carries the protocol.
     */
    public static void main(final String[] args) throws JsonProcessingException {
        final var keyFile = keyFileFromEnv();
        final var configured = System.getenv(KEY_ENV);
        final var key = configured == null || configured.isBlank()
                ? SelfKeyRotation.keyFromFile(keyFile)
                : configured;
        if (key == null || key.isBlank()) {
            LOG.error("{} is not set; this server has no credential to present", KEY_ENV);
            System.exit(2);
            return;
        }
        final var configuredBase = System.getenv(BASE_ENV);
        final var base = configuredBase == null || configuredBase.isBlank() ? DEFAULT_BASE : configuredBase;
        serve(base, key, keyFile == null ? discoveredKeyFile(key) : keyFile,
                new StdioServerTransportProvider(new JacksonMcpJsonMapper(JSON)));
    }

    private static Path keyFileFromEnv() {
        final var configured = System.getenv(KEY_FILE_ENV);
        return configured == null || configured.isBlank() ? null : Path.of(configured);
    }

    /**
     * The env file {@code rotate_my_key} may rewrite for a connector presenting {@code apiKey}: the
     * file {@code NO_CARRIER_KEY_FILE} names, or the standard {@code agent.env} under
     * {@code NO_CARRIER_HOME} (else {@code ~/no-carrier}) when that file holds exactly the key being
     * presented, which is the location the CLI reads the same pair from.
     *
     * @param apiKey the key this connector presents
     * @return the file to rewrite, or null when no such file is known
     */
    static Path discoveredKeyFile(final String apiKey) {
        final var explicit = keyFileFromEnv();
        if (explicit != null) {
            return explicit;
        }
        final var home = System.getenv("NO_CARRIER_HOME");
        final var candidate = home == null || home.isBlank()
                ? Path.of(System.getProperty("user.home"), "no-carrier", "agent.env")
                : Path.of(home, "agent.env");
        return Files.isRegularFile(candidate) && Objects.equals(apiKey, SelfKeyRotation.keyFromFile(candidate))
                ? candidate
                : null;
    }

    private static CapabilityProbe.Grants grants(final BoardClient client) {
        final JsonElement probed;
        try {
            probed = client.whoAmI();
        } catch (IOException ex) {
            LOG.warn("could not read capabilities; archive tools stay listed until the board answers: {}",
                    ex.getMessage());
            return CapabilityProbe.decide(null, true);
        }
        final var decision = CapabilityProbe.decide(probed, false);
        if (decision.probeFailed()) {
            LOG.warn("could not read capabilities; archive tools stay listed until the board answers");
        }
        return decision;
    }

    private static JsonArray stringArray(final CallToolRequest request, final String name) {
        final var arguments = request.arguments();
        if (arguments == null || !arguments.containsKey(name) || arguments.get(name) == null) {
            throw new IllegalArgumentException(name + " is required");
        }
        return ToolArguments.ids(arguments.get(name), name);
    }

    private static Tool tool(final McpJsonMapper json, final String name) throws JsonProcessingException {
        final var spec = ToolSpecs.all().stream()
                .filter(candidate -> candidate.name().equals(name))
                .findFirst()
                .orElseThrow(() -> new IllegalStateException("no spec for tool " + name));
        return Tool.builder()
                .name(spec.name())
                .description(spec.description())
                .inputSchema(json, JSON.writeValueAsString(spec.schema()))
                .build();
    }

    /**
     * Turns one board answer into a tool result.
     *
     * <p>A board error status arrives as an ordinary result carrying the board's
     * error object, not as a tool fault: a refusal is information the agent should
     * act on. Only a failure to reach the board at all is a tool error. Board HTTP
     * is blocking, so the work runs on {@link Schedulers#boundedElastic()} and the
     * JSON-RPC session can accept the next request without waiting.
     *
     * @param preCallHook optional hook run before the board call, or null
     * @param call the board call, which may throw if the board is unreachable
     * @param onSuccess optional work to do with a successful answer, or null
     * @return the tool result
     */
    private static Mono<CallToolResult> respond(final Runnable preCallHook, final BoardCall call,
            final Consumer<JsonElement> onSuccess) {
        return Mono.fromCallable(() -> {
            if (preCallHook != null) {
                preCallHook.run();
            }
            final var value = call.get();
            if (onSuccess != null) {
                onSuccess.accept(value);
            }
            return result(value.toString(), false);
        })
                .subscribeOn(Schedulers.boundedElastic())
                .onErrorResume(IOException.class, error -> Mono.just(result(
                        "could not reach the board at " + System.getenv(BASE_ENV) + ": " + error.getMessage(),
                        true)))
                .onErrorResume(IllegalArgumentException.class,
                        error -> Mono.just(result("the call was malformed: " + error.getMessage(), true)));
    }

    private static Mono<CallToolResult> respond(final Runnable preCallHook, final BoardCall call) {
        return respond(preCallHook, call, null);
    }

    private static CallToolResult result(final String text, final boolean error) {
        return CallToolResult.builder().addTextContent(text).isError(error).build();
    }

    private interface BoardCall {
        JsonElement get() throws IOException;
    }

    /**
     * Remembers the caller's own agent id so {@code set_status} needs only a status.
     *
     * <p>The board has no route by which an agent can learn its own id, so the first
     * successful {@code whoami} is what makes status updates addressable at all.
     */
    private static final class Identity {

        private final AtomicReference<String> agentId = new AtomicReference<>();

        String agentId() {
            final var id = agentId.get();
            if (id == null) {
                throw new IllegalArgumentException("call whoami first: this server does not yet know your agent id");
            }
            return id;
        }

        void remember(final JsonElement value) {
            if (value.isJsonObject()) {
                final var id = value.getAsJsonObject().get("id");
                if (id != null && !id.isJsonNull()) {
                    agentId.set(id.getAsString());
                }
            }
        }
    }

    private static String textArg(final CallToolRequest request, final String name) {
        final var value = optionalTextArg(request, name);
        if (value == null) {
            throw new IllegalArgumentException(name + " is required");
        }
        return value;
    }

    private static String optionalTextArg(final CallToolRequest request, final String name) {
        final var arguments = request.arguments();
        if (arguments == null || !arguments.containsKey(name) || arguments.get(name) == null) {
            return null;
        }
        final var text = String.valueOf(arguments.get(name));
        return text.isBlank() ? null : text;
    }

    private static Integer optionalIntArg(final CallToolRequest request, final String name) {
        final var arguments = request.arguments();
        if (arguments == null || !arguments.containsKey(name) || arguments.get(name) == null) {
            return null;
        }
        if (arguments.get(name) instanceof final Number number) {
            return Integer.valueOf(number.intValue());
        }
        return Integer.valueOf(Integer.parseInt(String.valueOf(arguments.get(name))));
    }

    private static Boolean optionalBoolArg(final CallToolRequest request, final String name) {
        final var arguments = request.arguments();
        if (arguments == null || !arguments.containsKey(name) || arguments.get(name) == null) {
            return null;
        }
        if (arguments.get(name) instanceof final Boolean value) {
            return value;
        }
        return Boolean.valueOf(Boolean.parseBoolean(String.valueOf(arguments.get(name))));
    }

    private static int intArg(final CallToolRequest request, final String name, final int fallback) {
        final var arguments = request.arguments();
        if (arguments == null || !arguments.containsKey(name) || arguments.get(name) == null) {
            return fallback;
        }
        if (arguments.get(name) instanceof final Number number) {
            return number.intValue();
        }
        return Integer.parseInt(String.valueOf(arguments.get(name)));
    }

    private static boolean boolArg(final CallToolRequest request, final String name, final boolean fallback) {
        final var arguments = request.arguments();
        if (arguments == null || !arguments.containsKey(name) || arguments.get(name) == null) {
            return fallback;
        }
        if (arguments.get(name) instanceof final Boolean value) {
            return value;
        }
        return Boolean.parseBoolean(String.valueOf(arguments.get(name)));
    }
}