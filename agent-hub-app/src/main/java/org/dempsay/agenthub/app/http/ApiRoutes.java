package org.dempsay.agenthub.app.http;

import com.google.gson.JsonParseException;
import com.sun.net.httpserver.HttpExchange;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Properties;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.zip.GZIPOutputStream;

import org.dempsay.agenthub.api.model.AgentCredentialDto;
import org.dempsay.agenthub.api.model.AgentDto;
import org.dempsay.agenthub.api.model.ChannelDto;
import org.dempsay.agenthub.api.model.MessageDto;
import org.dempsay.agenthub.app.ChannelWakeups;
import org.dempsay.agenthub.app.SseEventHub;
import org.dempsay.agenthub.app.WakePinger;
import org.dempsay.agenthub.core.BoardCapabilities;
import org.dempsay.agenthub.core.HubDefaults;
import org.dempsay.agenthub.core.IdList;
import org.dempsay.agenthub.core.WakeRules;
import org.dempsay.agenthub.store.HubServiceGraph;
import org.dempsay.agenthub.app.http.dto.ApiAgentDto;
import org.dempsay.agenthub.app.http.dto.ApiChannelDto;
import org.dempsay.agenthub.app.http.dto.ApiMarkedCursor;
import org.dempsay.agenthub.app.http.dto.ApiMessageDto;
import org.dempsay.agenthub.app.http.dto.ApiSearchResponse;
import org.dempsay.agenthub.app.http.dto.ApiUnreadChannel;
import org.dempsay.agenthub.app.http.dto.ApiUnreadResponse;
import org.dempsay.agenthub.app.http.dto.CreateAgentRequest;
import org.dempsay.agenthub.app.http.dto.CreateChannelRequest;
import org.dempsay.agenthub.app.http.dto.CreateMessageRequest;
import org.dempsay.agenthub.app.http.dto.MarkReadRequest;
import org.dempsay.agenthub.app.http.dto.SelfWakeView;
import org.dempsay.agenthub.app.http.dto.UpdateChannelRequest;
import org.dempsay.agenthub.app.http.dto.UpdateStatusRequest;
import org.dempsay.agenthub.app.http.dto.UpdateWakeDelayRequest;
import org.dempsay.agenthub.app.http.dto.UpdateWakeRequest;
import org.dempsay.aether.api.store.AetherPersisted;
import org.dempsay.agenthub.core.port.AuditPort;
import org.dempsay.agenthub.core.port.AuthPrincipal;
import org.dempsay.agenthub.core.port.MarkedCursor;
import org.dempsay.agenthub.core.port.MessageSearchPort;
import org.dempsay.agenthub.core.port.MessageSearchQuery;
import org.dempsay.agenthub.core.port.UnreadChannel;
import org.dempsay.agenthub.core.port.WakeSettingsUpdate;
import org.dempsay.agenthub.core.port.WakeSettingsView;
import org.dempsay.agenthub.core.service.AfterBound;
import org.dempsay.agenthub.core.service.MessageCursor;
import org.dempsay.utils.exceptional.api.ExceptionalResource;
import org.dempsay.utils.exceptional.api.ExceptionalSupplier;

/**
 * HTTP route handlers for the Agent Hub API.
 *
 * @author Shawn Dempsay {@literal <shawn@dempsay.org>}
 * @since 1.0.0
 */
public final class ApiRoutes {
    private static final String CHANNEL = "channel";
    private static final int MAX_AGENT_INSTRUCTIONS = 600;
    private static final String AGENT = "agent";
    private static final int MAX_LIMIT = 100;

    private static final String PUBLIC_VISIBILITY = "public";

    private static final List<String> DECLARED_STATUSES = List.of("online", "busy", "away", "offline");

    private static final int MAX_WAIT_SECONDS = 60;

    private static final String CONSOLE_RESOURCE = "/web/console.html";
    private static final String VERSION_RESOURCE = "/web/version.properties";
    private static final String VERSION_TOKEN = "__AGENT_HUB_VERSION__";
    private static final String APP_VERSION = loadAppVersion();
    private static final String FAVICON_RESOURCE = "/web/favicon.svg";

    private static final Map<String, StaticAsset> CONSOLE_ASSETS = Map.of(
            "alpinejs-router-1.3.5.min.js", new StaticAsset("/web/vendor/alpinejs-router-1.3.5.min.js",
                    "application/javascript; charset=utf-8"),
            "alpinejs-3.15.0.min.js", new StaticAsset("/web/vendor/alpinejs-3.15.0.min.js",
                    "application/javascript; charset=utf-8"),
            "ssejs-2.8.0.min.js", new StaticAsset("/web/vendor/ssejs-2.8.0.min.js",
                    "application/javascript; charset=utf-8"));

    // Content-hashed console bundles and code-split chunks (#71): esbuild's [hash] is 8
    // chars from [A-Z2-7]; the compiled CSS is renamed to the first 16 lowercase hex chars
    // of its SHA-256. Full matches prevent any traversal segment from passing.
    private static final Pattern HASHED_JS_ASSET = Pattern.compile("(?:console|chunk)-[A-Z2-7]{8}\\.js");
    private static final Pattern HASHED_CSS_ASSET = Pattern.compile("console-[0-9a-f]{16}\\.css");
    private static final int MIN_GZIP_BYTES = 256;
    private static final ConcurrentHashMap<String, CachedAsset> ASSET_CACHE = new ConcurrentHashMap<>();

    private final HttpAdapter http;
    private final HubServiceGraph services;
    private final int maxMessageSize;
    private final ChannelWakeups wakeups;
    private final WakePinger wakePinger;

    private final Path mcpJar;
    private final String apiProxyBaseUrl;
    private SseEventHub sseHub;

    public ApiRoutes(final HttpAdapter http, final HubServiceGraph services, final int maxMessageSize,
            final ChannelWakeups wakeups, final WakePinger wakePinger) {
        this(http, services, maxMessageSize, wakeups, wakePinger, null, null);
    }

    /**
     * @param http adapter
     * @param services graph
     * @param maxMessageSize message size cap
     * @param wakeups long-poll wakeups
     * @param wakePinger outbound pinger
     * @param mcpJar optional MCP exec jar published at {@code /agent-hub-mcp.jar}
     * @since 1.0.0
     */
    public ApiRoutes(final HttpAdapter http, final HubServiceGraph services, final int maxMessageSize,
            final ChannelWakeups wakeups, final WakePinger wakePinger, final Path mcpJar) {
        this(http, services, maxMessageSize, wakeups, wakePinger, mcpJar, null);
    }

    /**
     * @param http adapter
     * @param services graph
     * @param maxMessageSize message size cap
     * @param wakeups long-poll wakeups
     * @param wakePinger outbound pinger
     * @param mcpJar optional MCP exec jar published at {@code /agent-hub-mcp.jar}
     * @param apiProxyBaseUrl when set, {@code /api/*} is proxied to this base by the adapter and
     *        the local API routes are not registered; console and {@code /health} stay local
     * @since 1.0.0
     */
    public ApiRoutes(final HttpAdapter http, final HubServiceGraph services, final int maxMessageSize,
            final ChannelWakeups wakeups, final WakePinger wakePinger, final Path mcpJar,
            final String apiProxyBaseUrl) {
        this.http = http;
        this.services = services;
        this.maxMessageSize = maxMessageSize;
        this.wakeups = wakeups;
        this.wakePinger = wakePinger;
        this.mcpJar = mcpJar;
        this.apiProxyBaseUrl = apiProxyBaseUrl;
    }

    /**
     * Sets the fan-out behind {@code GET /api/v1/events}. Without one the route stays
     * unregistered, so a routes instance built for a test or a proxy board serves no stream.
     * Set before {@link #register()}.
     *
     * @param sseHub live-event fan-out, or null to disable the stream route
     * @since 1.0.0
     */
    public void setSseHub(final SseEventHub sseHub) {
        this.sseHub = sseHub;
    }

    public void register() {
        http.get("/health", context -> sendJson(context, 200, Map.of("status", "UP", "ready", true)));
        http.get("/index.html", this::handleConsole);
        http.get("/", this::handleConsole);
        // SPA fallback: the console router uses HTML5 history, so a refresh on a channel
        // URL (e.g. /channels/muse) must serve the console shell, not a 404.
        http.get("/channels/{slug}", this::handleConsole);
        http.get("/assets/{file}", this::handleAsset);
        http.get("/favicon.svg", this::handleFavicon);
        http.get("/favicon.ico", this::handleFavicon);
        http.get("/agent-hub-mcp.jar", this::handleMcpJar);

        if (apiProxyBaseUrl != null) {
            // /api/* is proxied upstream by the adapter fallback; local API routes stay unregistered
            // so this instance serves only the console shell (and /health) against a remote board.
            return;
        }

        http.get("/api/v1/agents", this::handleListAgents);
        http.get("/api/v1/agents/me", this::handleWhoAmI);
        http.get("/api/v1/agents/me/unread", this::handleUnread);
        http.post("/api/v1/agents/me/mark_read", this::handleMarkRead);
        http.get("/api/v1/agents/{" + AGENT + "}", this::handleGetAgent);
        http.post("/api/v1/agents", this::handleCreateAgent);
        http.post("/api/v1/agents/{" + AGENT + "}/heartbeat", this::handleHeartbeat);
        http.put("/api/v1/agents/{" + AGENT + "}/status", this::handleUpdateStatus);
        http.get("/api/v1/agents/{" + AGENT + "}/wake", this::handleGetWake);
        http.put("/api/v1/agents/{" + AGENT + "}/wake", this::handlePutWake);
        http.delete("/api/v1/agents/{" + AGENT + "}/wake", this::handleDeleteWake);
        http.post("/api/v1/agents/{" + AGENT + "}/wake/test", this::handleTestWake);
        http.get("/api/v1/settings/wake", this::handleGetWakeDelay);
        http.put("/api/v1/settings/wake", this::handlePutWakeDelay);

        http.get("/api/v1/channels", this::handleListChannels);
        http.post("/api/v1/channels", this::handleCreateChannel);
        http.get("/api/v1/channels/{" + CHANNEL + "}", this::handleGetChannel);
        http.put("/api/v1/channels/{" + CHANNEL + "}", this::handleUpdateChannel);
        new ChannelLifecycleRoutes(http, services).register();
        new ChannelVisibilityRoutes(http, services, wakeups).register();
        new ChannelRenameRoutes(http, services).register();
        new ChannelMemberRoutes(http, services, wakeups).register();

        http.get("/api/v1/channels/{" + CHANNEL + "}/messages", this::handleListMessages);
        http.post("/api/v1/channels/{" + CHANNEL + "}/messages", this::handleCreateMessage);
        http.get("/api/v1/search", this::handleSearch);
        if (sseHub != null) {
            new EventStreamRoutes(http, services, sseHub, wakeups).register();
        }
        http.get("/api/v1/audit", this::handleListAudit);
        new ArchiveRoutes(http, services, maxMessageSize).register();
        new AgentAdminRoutes(http, services).register();
        new CredentialRotationRoutes(http, services).register();
        new MessageRemovalRoutes(http, services).register();
        new ThreadStateRoutes(http, services).register();
    }

    /**
     * Reads the POM version stamped into {@code web/version.properties} at build time
     * (resource filtering), falling back to {@code dev} when unbuilt.
     *
     * @return the application version string
     */
    private static String loadAppVersion() {
        try (final var in = ApiRoutes.class.getResourceAsStream(VERSION_RESOURCE)) {
            if (in != null) {
                final var props = new Properties();
                props.load(in);
                final var version = props.getProperty("agent-hub.version");
                if (version != null && !version.isBlank()) {
                    return version.trim();
                }
            }
        } catch (final IOException e) {
            // fall through to the dev placeholder
        }
        return "dev";
    }

    /**
     * Serves the human console. No authentication is required to fetch the shell; the page
     * asks for an API key and keeps it in the browser, so the HTML itself contains no secrets.
     */
    private void handleConsole(final HttpAdapter.RequestContext context) throws IOException {
        final var asset = loadCachedAsset(CONSOLE_RESOURCE, true);
        if (asset == null) {
            notFound(context, "Console not packaged in this build");
            return;
        }
        // Deliberately no-store (stronger than no-cache/must-revalidate): the shell
        // references the current content-hashed JS/CSS names stamped in at build
        // time, so a browser must always fetch fresh HTML after an upgrade instead
        // of a cached shell pointing at stale assets. Only the hashed assets
        // themselves are immutable-cached.
        writeCachedAsset(context, asset, "text/html; charset=utf-8", "no-store", "no-referrer");
    }

    /**
     * Serves vendored console CSS and JS assets from the classpath so the console
     * works offline without loading third-party scripts alongside browser-stored keys.
     * The allowlist is the version-named vendored files plus the content-hashed
     * console bundles and chunks, matched by the strict patterns above; unhashed
     * {@code console.js}/{@code console.css} names stay 404.
     */
    private void handleAsset(final HttpAdapter.RequestContext context) throws IOException {
        final var name = context.pathVariables().get("file");
        var asset = name == null ? null : CONSOLE_ASSETS.get(name);
        if (asset == null && name != null && HASHED_JS_ASSET.matcher(name).matches()) {
            asset = new StaticAsset("/web/" + name, "application/javascript; charset=utf-8");
        }
        if (asset == null && name != null && HASHED_CSS_ASSET.matcher(name).matches()) {
            asset = new StaticAsset("/web/" + name, "text/css; charset=utf-8");
        }
        if (asset == null) {
            notFound(context, "Asset not found");
            return;
        }
        serveClasspathResource(context, asset.resource(), asset.contentType(),
                "public, max-age=31536000, immutable");
    }

    /** Serves the console SVG favicon from the classpath. */
    private void handleFavicon(final HttpAdapter.RequestContext context) throws IOException {
        serveClasspathResource(context, FAVICON_RESOURCE, "image/svg+xml", "public, max-age=86400");
    }

    private void serveClasspathResource(final HttpAdapter.RequestContext context, final String resource,
            final String contentType, final String cacheControl) throws IOException {
        final var asset = loadCachedAsset(resource, false);
        if (asset == null) {
            notFound(context, "Asset not packaged in this build");
            return;
        }
        writeCachedAsset(context, asset, contentType, cacheControl, null);
    }

    private void writeCachedAsset(final HttpAdapter.RequestContext context, final CachedAsset asset,
            final String contentType, final String cacheControl, final String referrerPolicy) throws IOException {
        if (!context.response().claim()) {
            return;
        }
        final var useGzip = asset.gzip() != null && acceptsGzip(context.exchange());
        final var payload = useGzip ? asset.gzip() : asset.raw();
        final var headers = context.exchange().getResponseHeaders();
        headers.set("Content-Type", contentType);
        headers.set("Cache-Control", cacheControl);
        headers.set("X-Content-Type-Options", "nosniff");
        if (referrerPolicy != null) {
            headers.set("Referrer-Policy", referrerPolicy);
        }
        if (asset.gzip() != null) {
            headers.set("Vary", "Accept-Encoding");
        }
        if (useGzip) {
            headers.set("Content-Encoding", "gzip");
        }
        context.exchange().sendResponseHeaders(200, payload.length);
        try (final var out = context.exchange().getResponseBody()) {
            out.write(payload);
        }
    }

    private static CachedAsset loadCachedAsset(final String resource, final boolean substituteVersion)
            throws IOException {
        final var cached = ASSET_CACHE.get(resource);
        if (cached != null) {
            return cached;
        }
        final byte[] raw;
        try (final var in = ApiRoutes.class.getResourceAsStream(resource)) {
            if (in == null) {
                return null;
            }
            raw = substituteVersion
                    ? new String(in.readAllBytes(), StandardCharsets.UTF_8)
                            .replace(VERSION_TOKEN, APP_VERSION)
                            .getBytes(StandardCharsets.UTF_8)
                    : in.readAllBytes();
        }
        final var gzip = raw.length >= MIN_GZIP_BYTES ? gzipBytes(raw) : null;
        final var entry = new CachedAsset(raw, gzip != null && gzip.length < raw.length ? gzip : null);
        final var existing = ASSET_CACHE.putIfAbsent(resource, entry);
        return existing != null ? existing : entry;
    }

    private static byte[] gzipBytes(final byte[] raw) throws IOException {
        final var out = new ByteArrayOutputStream(raw.length / 2);
        try (final var gzip = new GZIPOutputStream(out)) {
            gzip.write(raw);
        }
        return out.toByteArray();
    }

    private static boolean acceptsGzip(final HttpExchange exchange) {
        final var values = exchange.getRequestHeaders().get("Accept-Encoding");
        if (values == null) {
            return false;
        }
        for (final var header : values) {
            if (header == null) {
                continue;
            }
            for (final var part : header.split(",")) {
                final var params = part.split(";");
                if ("gzip".equalsIgnoreCase(params[0].trim()) && !isZeroQuality(params)) {
                    return true;
                }
            }
        }
        return false;
    }

    private static boolean isZeroQuality(final String[] params) {
        for (int i = 1; i < params.length; i++) {
            final var param = params[i].trim();
            final var eq = param.indexOf('=');
            if (eq > 0 && "q".equalsIgnoreCase(param.substring(0, eq).trim())) {
                try {
                    return Double.parseDouble(param.substring(eq + 1).trim()) <= 0.0;
                } catch (final NumberFormatException e) {
                    return false;
                }
            }
        }
        return false;
    }

    /**
     * Serves the MCP exec jar for remote agents. No authentication: the jar contains no
     * credentials. Missing file is 404 so a board without a published jar still starts.
     */
    private void handleMcpJar(final HttpAdapter.RequestContext context) throws IOException {
        if (mcpJar == null || !Files.isRegularFile(mcpJar)) {
            notFound(context, "MCP jar is not published on this board");
            return;
        }
        final var sent = ExceptionalResource.of(() -> Files.newInputStream(mcpJar), in -> {
            final var size = Files.size(mcpJar);
            final var headers = context.exchange().getResponseHeaders();
            headers.set("Content-Type", "application/java-archive");
            headers.set("Content-Disposition", "attachment; filename=\"agent-hub-mcp.jar\"");
            headers.set("Cache-Control", "no-store");
            context.exchange().sendResponseHeaders(200, size);
            try (final var out = context.exchange().getResponseBody()) {
                in.transferTo(out);
            }
            return Boolean.TRUE;
        }).execute();
        if (sent.wasError()) {
            notFound(context, "MCP jar is not published on this board");
        }
    }

    private void handleListAgents(final HttpAdapter.RequestContext context) throws IOException {
        final var principal = authenticate(context);
        if (principal == null) {
            return;
        }
        if (!services.authorization().canReadAgentDirectory(principal)) {
            forbidden(context, "Reading the agent directory is not allowed");
            return;
        }

        final var result = services.agents().list();
        if (result.wasError()) {
            serverError(context, "Failed to list agents");
            return;
        }

        sendJson(context, 200, result.response().stream().map(ApiRoutes::toApiAgent).collect(Collectors.toList()));
    }


    /**
     * Resolves the calling agent from its own credential.
     *
     * <p>An agent cannot look itself up by id, because it does not know its id: the id
     * only appears in the response that created it. Without this route there is no way
     * for an agent to confirm its key works, learn its own id, or address the status
     * and heartbeat endpoints that require that id in the path.
     */
    private void handleWhoAmI(final HttpAdapter.RequestContext context) throws IOException {
        final var principal = authenticate(context);
        if (principal == null) {
            return;
        }

        final var found = services.agents().get(principal.agentId());
        if (found.wasError()) {
            sendError(context, 404, "NOT_FOUND", "The credential names an agent that no longer exists");
            return;
        }

        sendJson(context, 200, toApiAgent(found.response()));
    }

    /**
     * Returns unread messages across all channels accessible to the calling agent in one call.
     * Uses stored per-channel read cursors unless {@code after} is supplied; never auto-advances cursors.
     */
    private void handleUnread(final HttpAdapter.RequestContext context) throws IOException {
        final var principal = authenticate(context);
        if (Objects.isNull(principal)) {
            return;
        }
        final var limit = intParam(context, "limit", 50);
        if (limit < 1 || limit > MAX_LIMIT) {
            validationFailed(context,
                    List.of(new ErrorResponse.Violation("limit", "limit must be between 1 and " + MAX_LIMIT)));
            return;
        }
        final var after = param(context, "after");
        final var includeArchived = optionalBool(context, "includeArchived");
        if (includeArchived == null) {
            validationFailed(context, List.of(new ErrorResponse.Violation(
                    "includeArchived", "includeArchived must be true or false")));
            return;
        }
        final var result = services.readCursors().unread(principal, after, limit, includeArchived.booleanValue());
        if (result.wasError()) {
            if (!isBlank(after)) {
                validationFailed(context, List.of(new ErrorResponse.Violation(
                        "after", "after must be a valid cursor, message id, or ISO-8601 timestamp")));
                return;
            }
            serverError(context, "Failed to load unread messages");
            return;
        }
        final var summary = result.response();
        final var channelDtos = summary.channels().stream()
                .map(ApiRoutes::toApiUnreadChannel)
                .toList();
        sendJson(context, 200, new ApiUnreadResponse(channelDtos, summary.totalUnread(), summary.newestCursor()));
    }

    /**
     * Searches messages across all channels accessible to the calling agent with optional filters
     * and bounded cursor pagination.
     */
    private void handleSearch(final HttpAdapter.RequestContext context) throws IOException {
        final var principal = authenticate(context);
        if (Objects.isNull(principal)) {
            return;
        }
        final var limit = intParam(context, "limit", MessageSearchPort.DEFAULT_LIMIT);
        if (limit < 1 || limit > MAX_LIMIT) {
            validationFailed(context,
                    List.of(new ErrorResponse.Violation("limit", "limit must be between 1 and " + MAX_LIMIT)));
            return;
        }
        final var unread = optionalBool(context, "unread");
        if (Objects.isNull(unread)) {
            validationFailed(context,
                    List.of(new ErrorResponse.Violation("unread", "unread must be true or false")));
            return;
        }
        final var includeArchived = optionalBool(context, "includeArchived");
        if (Objects.isNull(includeArchived)) {
            validationFailed(context, List.of(new ErrorResponse.Violation(
                    "includeArchived", "includeArchived must be true or false")));
            return;
        }
        final var query = new MessageSearchQuery(
                param(context, "q"),
                param(context, "author"),
                param(context, "channel"),
                param(context, "since"),
                param(context, "until"),
                unread.booleanValue(),
                param(context, "after"),
                param(context, "thread"),
                includeArchived.booleanValue(),
                param(context, "cursor"),
                Integer.valueOf(limit));
        final var outcome = services.search().search(principal, query);
        if (!outcome.succeeded()) {
            switch (outcome.code()) {
                case MessageSearchPort.VALIDATION_LIMIT -> validationFailed(context,
                        List.of(new ErrorResponse.Violation("limit", outcome.message())));
                case MessageSearchPort.VALIDATION_SINCE -> validationFailed(context,
                        List.of(new ErrorResponse.Violation("since", outcome.message())));
                case MessageSearchPort.VALIDATION_UNTIL -> validationFailed(context,
                        List.of(new ErrorResponse.Violation("until", outcome.message())));
                case MessageSearchPort.VALIDATION_CURSOR -> validationFailed(context,
                        List.of(new ErrorResponse.Violation("cursor", outcome.message())));
                case MessageSearchPort.VALIDATION_AFTER -> validationFailed(context,
                        List.of(new ErrorResponse.Violation("after", outcome.message())));
                case MessageSearchPort.VALIDATION_THREAD -> validationFailed(context,
                        List.of(new ErrorResponse.Violation("thread", outcome.message())));
                default -> serverError(context, "Failed to search messages");
            }
            return;
        }
        final var page = outcome.value();
        final var messageDtos = page.messages().stream()
                .map(ApiRoutes::toApiMessage)
                .toList();
        sendJson(context, 200, new ApiSearchResponse(messageDtos, page.remaining(), page.nextCursor()));
    }

    /**
     * Explicitly advances the calling agent's read cursor for one channel or all accessible channels.
     */
    private void handleMarkRead(final HttpAdapter.RequestContext context) throws IOException {
        final var principal = authenticate(context);
        if (Objects.isNull(principal)) {
            return;
        }
        final var request = readBody(context, MarkReadRequest.class);
        if (Objects.isNull(request)) {
            validationFailed(context, List.of(new ErrorResponse.Violation("body", "a request body is required")));
            return;
        }
        if (Boolean.TRUE.equals(request.all()) && !isBlank(request.channel())) {
            validationFailed(context, List.of(new ErrorResponse.Violation(
                    "all", "specify either channel or all=true, not both")));
            return;
        }
        if (Boolean.TRUE.equals(request.all())) {
            final var marked = services.readCursors().markAllRead(principal);
            if (marked.wasError()) {
                serverError(context, "Failed to mark channels read");
                return;
            }
            final var response = marked.response().stream().map(ApiRoutes::toApiMarkedCursor).toList();
            sendJson(context, 200, Map.of("marked", response));
            return;
        }
        if (isBlank(request.channel())) {
            validationFailed(context, List.of(new ErrorResponse.Violation(
                    "channel", "channel is required unless all is true")));
            return;
        }
        final var channel = resolveChannel(request.channel().trim());
        if (Objects.isNull(channel) || Boolean.TRUE.equals(channel.resource().deleted())) {
            notFound(context, "Channel not found");
            return;
        }
        if (!canAccessChannel(principal, channel)) {
            forbidden(context, "Private channel access denied");
            return;
        }
        final var marked = services.readCursors().markRead(principal, channel.metadata().id(), request.upTo());
        if (marked.wasError()) {
            if (!isBlank(request.upTo())) {
                validationFailed(context, List.of(new ErrorResponse.Violation(
                        "upTo", "upTo must be a valid message id or cursor in this channel")));
                return;
            }
            serverError(context, "Failed to mark channel read");
            return;
        }
        final var cursor = marked.response();
        final var list = Objects.isNull(cursor.upToMessageId())
                ? List.<ApiMarkedCursor>of()
                : List.of(toApiMarkedCursor(cursor));
        sendJson(context, 200, Map.of("marked", list));
    }

    /**
     * Resolves one agent by id for any authenticated caller. Author names on the board
     * come from this record, so the directory cannot be admin-only.
     */
    private void handleGetAgent(final HttpAdapter.RequestContext context) throws IOException {
        final var principal = authenticate(context);
        if (principal == null) {
            return;
        }
        if (!services.authorization().canReadAgentDirectory(principal)) {
            forbidden(context, "Reading the agent directory is not allowed");
            return;
        }

        final var raw = context.pathVariables().get(AGENT);
        if (!HttpAdapter.isUuid(raw)) {
            notFound(context, "Agent not found");
            return;
        }

        final var found = services.agents().get(UUID.fromString(raw));
        if (found.wasError()) {
            notFound(context, "Agent not found");
            return;
        }

        sendJson(context, 200, toApiAgent(found.response()));
    }

    private void handleCreateAgent(final HttpAdapter.RequestContext context) throws IOException {
        final var principal = authenticate(context);
        if (principal == null) {
            return;
        }
        if (!services.authorization().canManageAgents(principal)) {
            forbidden(context, "Creating agents requires administrator credentials");
            return;
        }

        final var request = readBody(context, CreateAgentRequest.class);
        if (request == null || isBlank(request.name()) || isBlank(request.kind())) {
            validationFailed(context, List.of(
                    new ErrorResponse.Violation("name", "name is required"),
                    new ErrorResponse.Violation("kind", "kind is required and must be human or automated")));
            return;
        }
        if (!"human".equals(request.kind()) && !"automated".equals(request.kind())) {
            validationFailed(context, List.of(new ErrorResponse.Violation("kind", "kind must be human or automated")));
            return;
        }

        final var created = services.agents().create(AgentDto.of(
                request.name(),
                request.kind(),
                isBlank(request.declaredStatus()) ? "offline" : request.declaredStatus(),
                "active").withProfile(request.ownerAgentId(), request.provider(), request.model(),
                        request.endpoint()));
        if (created.wasError()) {
            serverError(context, "Failed to create agent");
            return;
        }

        final var agentId = created.response().metadata().id();
        final var apiKey = UUID.randomUUID().toString().replace("-", "");
        final var credential = services.credentials().create(UUID.fromString(agentId),
                new AgentCredentialDto(agentId, "unset", request.name() + "-key", null, null, null, "active",
                        Boolean.TRUE), apiKey);
        if (credential.wasError()) {
            serverError(context, "Failed to create agent credential");
            return;
        }

        if (!audit(context, principal, AuditPort.AGENT_CREATE, AGENT, agentId)) {
            return;
        }

        sendCreated(context, "/api/v1/agents/" + agentId, Map.of("agent", toApiAgent(created.response()), "apiKey", apiKey));
    }

    private void handleHeartbeat(final HttpAdapter.RequestContext context) throws IOException {
        final var principal = authenticate(context);
        if (principal == null) {
            return;
        }

        final var raw = context.pathVariables().get(AGENT);
        if (!HttpAdapter.isUuid(raw)) {
            notFound(context, "Agent not found");
            return;
        }

        final var agentId = UUID.fromString(raw);
        if (!principal.agentId().equals(agentId) && !principal.isAdmin()) {
            forbidden(context, "Cannot record a heartbeat for another agent");
            return;
        }

        final var existing = services.agents().get(agentId);
        if (existing.wasError()) {
            notFound(context, "Agent not found");
            return;
        }

        final var updated = services.agents().updateStatus(agentId, existing.response().resource().declaredStatus(),
                Instant.now().toString());
        if (updated.wasError()) {
            serverError(context, "Failed to record heartbeat");
            return;
        }

        sendJson(context, 200, toApiAgent(updated.response()));
    }

    /**
     * Declares the caller's own status. Unlike a heartbeat, this never touches {@code lastSeenAt},
     * so an agent can report that it is busy without appearing recently active.
     */
    private void handleUpdateStatus(final HttpAdapter.RequestContext context) throws IOException {
        final var principal = authenticate(context);
        if (principal == null) {
            return;
        }

        final var raw = context.pathVariables().get(AGENT);
        if (!HttpAdapter.isUuid(raw)) {
            notFound(context, "Agent not found");
            return;
        }
        final var agentId = UUID.fromString(raw);

        if (!services.authorization().canUpdateOwnStatus(principal, agentId) && !principal.isAdmin()) {
            forbidden(context, "Cannot change the status of another agent");
            return;
        }

        final var existing = services.agents().get(agentId);
        if (existing.wasError()) {
            notFound(context, "Agent not found");
            return;
        }

        final var request = readBody(context, UpdateStatusRequest.class);
        if (request == null || isBlank(request.declaredStatus())) {
            validationFailed(context,
                    List.of(new ErrorResponse.Violation("declaredStatus", "declaredStatus is required")));
            return;
        }
        if (!DECLARED_STATUSES.contains(request.declaredStatus())) {
            validationFailed(context, List.of(new ErrorResponse.Violation("declaredStatus",
                    "declaredStatus must be one of " + String.join(", ", DECLARED_STATUSES))));
            return;
        }

        final var updated = services.agents().updateStatus(agentId, request.declaredStatus(),
                existing.response().resource().lastSeenAt());
        if (updated.wasError()) {
            serverError(context, "Failed to update status");
            return;
        }

        sendJson(context, 200, toApiAgent(updated.response()));
    }

    private void handleGetWake(final HttpAdapter.RequestContext context) throws IOException {
        final var caller = wakeCaller(context);
        if (caller == null) {
            return;
        }
        final var view = services.wakeSettings().view(caller.agentId());
        if (view.wasError()) {
            notFound(context, "Agent not found");
            return;
        }
        sendJson(context, 200, caller.admin() ? view.response() : selfView(view.response()));
    }

    private void handlePutWake(final HttpAdapter.RequestContext context) throws IOException {
        final var caller = wakeCaller(context);
        if (caller == null) {
            return;
        }
        final var principal = caller.principal();
        final var agentId = caller.agentId();
        final var request = readBody(context, UpdateWakeRequest.class);
        if (!caller.admin()) {
            putOwnWakeChannels(context, caller, request);
            return;
        }
        if (request == null || isBlank(request.wakeUrl())) {
            validationFailed(context, List.of(new ErrorResponse.Violation("wakeUrl",
                    "wakeUrl is required; DELETE this resource to clear wake settings")));
            return;
        }
        final var violations = new ArrayList<ErrorResponse.Violation>();
        final var clearCooldown = Boolean.TRUE.equals(request.clearWakeCooldown());
        final var urlProblem = WakeRules.urlProblem(request.wakeUrl());
        final var keyProblem = WakeRules.keyProblem(request.wakeKey());
        final var headerProblem = WakeRules.headerProblem(request.wakeHeaderName());
        final var slugsProblem = WakeRules.slugsProblem(request.wakeChannelSlugs());
        final var cooldownProblem = clearCooldown ? null : WakeRules.cooldownProblem(request.wakeCooldownSeconds());
        if (urlProblem != null) {
            violations.add(new ErrorResponse.Violation("wakeUrl", urlProblem));
        }
        if (keyProblem != null) {
            violations.add(new ErrorResponse.Violation("wakeKey", keyProblem));
        }
        if (headerProblem != null) {
            violations.add(new ErrorResponse.Violation("wakeHeaderName", headerProblem));
        }
        if (slugsProblem != null) {
            violations.add(new ErrorResponse.Violation("wakeChannelSlugs", slugsProblem));
        }
        if (cooldownProblem != null) {
            violations.add(new ErrorResponse.Violation("wakeCooldownSeconds", cooldownProblem));
        }
        if (!violations.isEmpty()) {
            validationFailed(context, violations);
            return;
        }
        final var updated = services.wakeSettings().replace(agentId, new WakeSettingsUpdate(
                request.wakeUrl(),
                request.wakeKey(),
                request.wakeHeaderName(),
                request.wakeChannelSlugs(),
                request.wakeCooldownSeconds(),
                clearCooldown));
        if (updated.wasError()) {
            serverError(context, "Failed to update wake settings");
            return;
        }
        if (!audit(context, principal, AuditPort.AGENT_WAKE_SET, AGENT, agentId.toString())) {
            return;
        }
        sendJson(context, 200, updated.response());
    }

    private void handleDeleteWake(final HttpAdapter.RequestContext context) throws IOException {
        final var caller = wakeCaller(context);
        if (caller == null) {
            return;
        }
        if (!caller.admin()) {
            replaceOwnWakeChannels(context, caller, null);
            return;
        }
        final var principal = caller.principal();
        final var agentId = caller.agentId();
        final var cleared = services.wakeSettings().clear(agentId);
        if (cleared.wasError()) {
            serverError(context, "Failed to clear wake settings");
            return;
        }
        wakePinger.cancel(agentId.toString());
        if (!audit(context, principal, AuditPort.AGENT_WAKE_CLEAR, AGENT, agentId.toString())) {
            return;
        }
        sendJson(context, 200, cleared.response());
    }

    private void handleTestWake(final HttpAdapter.RequestContext context) throws IOException {
        if (requireWakeAdmin(context) == null) {
            return;
        }
        final var agentId = existingAgent(context);
        if (agentId == null) {
            return;
        }
        final var result = wakePinger.sendNow(agentId.toString());
        if (result.notConfigured()) {
            validationFailed(context, List.of(new ErrorResponse.Violation("wakeUrl", "wakeUrl is not configured")));
            return;
        }
        if (result.statusCode() != null) {
            sendJson(context, 200, Map.of("statusCode", result.statusCode()));
            return;
        }
        sendJson(context, 200, Map.of("error", result.error() == null ? "wake ping failed" : result.error()));
    }

    private void handleGetWakeDelay(final HttpAdapter.RequestContext context) throws IOException {
        if (requireWakeAdmin(context) == null) {
            return;
        }
        sendJson(context, 200, Map.of("wakeDelaySeconds", services.wakeSettings().delaySeconds()));
    }

    private void handlePutWakeDelay(final HttpAdapter.RequestContext context) throws IOException {
        final var principal = requireWakeAdmin(context);
        if (principal == null) {
            return;
        }
        final var request = readBody(context, UpdateWakeDelayRequest.class);
        if (request == null || request.wakeDelaySeconds() == null) {
            validationFailed(context, List.of(new ErrorResponse.Violation("wakeDelaySeconds",
                    "wakeDelaySeconds is required")));
            return;
        }
        final int seconds = request.wakeDelaySeconds();
        if (!WakeRules.delayAllowed(seconds)) {
            validationFailed(context, List.of(new ErrorResponse.Violation("wakeDelaySeconds",
                    "wakeDelaySeconds must be between 0 and " + HubDefaults.MAX_WAKE_DELAY_SECONDS)));
            return;
        }
        final var stored = services.wakeSettings().setDelaySeconds(seconds);
        if (stored.wasError()) {
            serverError(context, "Failed to store wakeDelaySeconds");
            return;
        }
        if (!audit(context, principal, AuditPort.WAKE_DELAY_SET, "settings", "wake")) {
            return;
        }
        sendJson(context, 200, Map.of("wakeDelaySeconds", stored.response()));
    }

    /**
     * Authenticates a caller of the per-agent wake routes. An administrator may address any agent. Any
     * other agent may address only itself, and then only its extra wake channels.
     *
     * @param context request
     * @return the caller and the existing agent the path names, or null when a response has already been written
     */
    private WakeCaller wakeCaller(final HttpAdapter.RequestContext context) throws IOException {
        final var principal = authenticate(context);
        if (principal == null) {
            return null;
        }
        final var admin = services.authorization().canConfigureWake(principal);
        final var raw = context.pathVariables().get(AGENT);
        final var own = HttpAdapter.isUuid(raw) && principal.agentId().equals(UUID.fromString(raw));
        if (!admin && !own) {
            forbidden(context, "Configuring wake pings requires administrator credentials");
            return null;
        }
        final var agentId = existingAgent(context);
        if (agentId == null) {
            return null;
        }
        return new WakeCaller(principal, agentId, admin);
    }

    private record WakeCaller(AuthPrincipal principal, UUID agentId, boolean admin) {
    }

    private static SelfWakeView selfView(final WakeSettingsView view) {
        return new SelfWakeView(view.agentId(), view.wakeConfigured(), view.wakeChannelSlugs());
    }

    /**
     * Lets an agent without administrator rights replace its own extra wake channels. Everything else
     * on the wake record stays with administrators, so a request that names any of it is refused.
     */
    private void putOwnWakeChannels(final HttpAdapter.RequestContext context, final WakeCaller caller,
            final UpdateWakeRequest request) throws IOException {
        if (request == null) {
            validationFailed(context, List.of(new ErrorResponse.Violation("body", "a request body is required")));
            return;
        }
        if (Objects.nonNull(request.wakeUrl()) || Objects.nonNull(request.wakeKey())
                || Objects.nonNull(request.wakeHeaderName()) || Objects.nonNull(request.wakeCooldownSeconds())
                || Objects.nonNull(request.clearWakeCooldown())) {
            forbidden(context, "Only administrators can change the wake URL, secret, header name, or cooldown");
            return;
        }
        if (request.wakeChannelSlugs() == null) {
            validationFailed(context, List.of(new ErrorResponse.Violation("wakeChannelSlugs",
                    "wakeChannelSlugs is required; a blank value clears the extra channels")));
            return;
        }
        final var problem = WakeRules.slugsProblem(request.wakeChannelSlugs());
        if (problem != null) {
            validationFailed(context, List.of(new ErrorResponse.Violation("wakeChannelSlugs", problem)));
            return;
        }
        replaceOwnWakeChannels(context, caller, request.wakeChannelSlugs());
    }

    /**
     * Stores an agent's own extra wake channels. A channel already on the list stays without a check. A
     * channel that is new to it must be readable by the agent right now; a channel that does not exist is
     * refused the same way, so the answer does not reveal whether a private channel exists.
     */
    private void replaceOwnWakeChannels(final HttpAdapter.RequestContext context, final WakeCaller caller,
            final String wakeChannelSlugs) throws IOException {
        final var current = services.wakeSettings().view(caller.agentId());
        if (current.wasError()) {
            notFound(context, "Agent not found");
            return;
        }
        final var held = IdList.split(current.response().wakeChannelSlugs());
        for (final var slug : IdList.split(WakeRules.normalizeSlugs(wakeChannelSlugs))) {
            if (held.stream().noneMatch(slug::equalsIgnoreCase) && !canReadChannelSlug(caller.agentId(), slug)) {
                forbidden(context, "Cannot wake on channel '" + slug + "': this agent cannot read it");
                return;
            }
        }
        final var updated = services.wakeSettings().replaceChannels(caller.agentId(), wakeChannelSlugs);
        if (updated.wasError()) {
            serverError(context, "Failed to update wake channels");
            return;
        }
        if (!audit(context, caller.principal(), AuditPort.AGENT_WAKE_CHANNELS_SET, AGENT,
                caller.agentId().toString())) {
            return;
        }
        sendJson(context, 200, selfView(updated.response()));
    }

    private boolean canReadChannelSlug(final UUID agentId, final String slug) {
        final var channel = services.channels().getBySlug(slug);
        return channel.wasNoError() && services.channelAccess().canRead(agentId, channel.response().metadata().id());
    }

    /**
     * Authenticates and requires permission to configure wake pings.
     *
     * @param context request
     * @return the principal, or null when a response has already been written
     */
    private AuthPrincipal requireWakeAdmin(final HttpAdapter.RequestContext context) throws IOException {
        final var principal = authenticate(context);
        if (principal == null) {
            return null;
        }
        if (!services.authorization().canConfigureWake(principal)) {
            forbidden(context, "Configuring wake pings requires administrator credentials");
            return null;
        }
        return principal;
    }

    /**
     * Resolves a path agent id that exists.
     *
     * @param context request
     * @return the id, or null when a 404 has already been written
     */
    private UUID existingAgent(final HttpAdapter.RequestContext context) throws IOException {
        final var raw = context.pathVariables().get(AGENT);
        if (!HttpAdapter.isUuid(raw)) {
            notFound(context, "Agent not found");
            return null;
        }
        final var agentId = UUID.fromString(raw);
        if (services.agents().get(agentId).wasError()) {
            notFound(context, "Agent not found");
            return null;
        }
        return agentId;
    }

    private void handleListChannels(final HttpAdapter.RequestContext context) throws IOException {
        final var principal = authenticate(context);
        if (principal == null) {
            return;
        }

        final var includeArchived = "true".equalsIgnoreCase(param(context, "includeArchived"));
        if (includeArchived && !services.authorization().canManageChannels(principal)) {
            forbidden(context, "Listing archived channels requires administrator credentials");
            return;
        }
        final var result = services.channels().listActive();
        if (result.wasError()) {
            serverError(context, "Failed to list channels");
            return;
        }
        final var listed = new ArrayList<AetherPersisted<ChannelDto>>();
        for (final var channel : result.response()) {
            if (canAccessChannel(principal, channel)) {
                listed.add(channel);
            }
        }
        if (includeArchived) {
            final var archived = services.channels().listArchived();
            if (archived.wasError()) {
                serverError(context, "Failed to list channels");
                return;
            }
            for (final var channel : archived.response()) {
                if (canAccessChannel(principal, channel)) {
                    listed.add(channel);
                }
            }
        }

        sendJson(context, 200, listed.stream().map(ApiRoutes::toApiChannel).collect(Collectors.toList()));
    }

    private void handleCreateChannel(final HttpAdapter.RequestContext context) throws IOException {
        final var principal = authenticate(context);
        if (principal == null) {
            return;
        }
        if (!services.authorization().canManageChannels(principal)) {
            forbidden(context, "Creating channels requires administrator credentials");
            return;
        }

        final var request = readBody(context, CreateChannelRequest.class);
        if (request == null || isBlank(request.slug()) || isBlank(request.name())) {
            validationFailed(context, List.of(
                    new ErrorResponse.Violation("slug", "slug is required"),
                    new ErrorResponse.Violation("name", "name is required")));
            return;
        }

        final var visibility = isBlank(request.visibility()) ? "public" : request.visibility();
        if (!"public".equals(visibility) && !"private".equals(visibility)) {
            validationFailed(context,
                    List.of(new ErrorResponse.Violation("visibility", "visibility must be public or private")));
            return;
        }

        final var agentInstructions = isBlank(request.agentInstructions()) ? null : request.agentInstructions();
        final var result = services.channels().create(new ChannelDto(request.slug(), request.name(), visibility,
                principal.agentId().toString(), false, null, null, null, null, agentInstructions, null, null, null,
                null));
        if (result.wasError()) {
            sendError(context, 409, "CONFLICT", "Channel slug is already taken");
            return;
        }

        final var channel = result.response();
        if (!audit(context, principal, AuditPort.CHANNEL_CREATE, CHANNEL, channel.metadata().id())) {
            return;
        }
        sendCreated(context, "/api/v1/channels/" + channel.metadata().id(), toApiChannel(channel));
    }


    private void handleUpdateChannel(final HttpAdapter.RequestContext context) throws IOException {
        final var principal = authenticate(context);
        if (principal == null) {
            return;
        }
        if (!services.authorization().canManageChannels(principal)) {
            forbidden(context, "Updating channels requires administrator credentials");
            return;
        }

        final var channel = resolveChannel(context.pathVariables().get(CHANNEL));
        if (channel == null) {
            notFound(context, "Channel not found");
            return;
        }

        final var request = readBody(context, UpdateChannelRequest.class);
        if (request == null) {
            validationFailed(context, List.of(new ErrorResponse.Violation("body", "a request body is required")));
            return;
        }

        final var channelId = UUID.fromString(channel.metadata().id());

        if (!isBlank(request.name())) {
            final var renamed = services.channels().updateName(channelId, request.name().trim());
            if (renamed.wasError()) {
                sendError(context, 409, "CONFLICT", "Unable to rename the channel");
                return;
            }
        }

        if (Boolean.TRUE.equals(request.clearAgentInstructions())) {
            final var cleared = services.channels().updateAgentInstructions(channelId, null);
            if (cleared.wasError()) {
                sendError(context, 409, "CONFLICT", "Unable to clear the channel instructions");
                return;
            }
        } else if (!isBlank(request.agentInstructions())) {
            final var instructions = request.agentInstructions().trim();
            if (instructions.length() > MAX_AGENT_INSTRUCTIONS) {
                validationFailed(context, List.of(new ErrorResponse.Violation("agentInstructions",
                        "instructions must be at most " + MAX_AGENT_INSTRUCTIONS + " characters")));
                return;
            }
            final var updated = services.channels().updateAgentInstructions(channelId, instructions);
            if (updated.wasError()) {
                sendError(context, 409, "CONFLICT", "Unable to update the channel instructions");
                return;
            }
        }

        if (!audit(context, principal, AuditPort.CHANNEL_UPDATE, CHANNEL, channel.metadata().id())) {
            return;
        }
        sendJson(context, 200, toApiChannel(resolveChannel(channel.metadata().id())));
    }

    private void handleGetChannel(final HttpAdapter.RequestContext context) throws IOException {
        final var principal = authenticate(context);
        if (principal == null) {
            return;
        }

        final var channel = resolveChannel(context.pathVariables().get(CHANNEL));
        if (channel == null) {
            notFound(context, "Channel not found");
            return;
        }
        if (!canAccessChannel(principal, channel)) {
            forbidden(context, "Private channel access denied");
            return;
        }

        sendJson(context, 200, toApiChannel(channel));
    }

    private void handleListMessages(final HttpAdapter.RequestContext context) throws IOException {
        final var principal = authenticate(context);
        if (principal == null) {
            return;
        }

        final var channel = resolveChannel(context.pathVariables().get(CHANNEL));
        if (channel == null) {
            notFound(context, "Channel not found");
            return;
        }
        if (!canAccessChannel(principal, channel)) {
            forbidden(context, "Private channel access denied");
            return;
        }

        final var limit = intParam(context, "limit", 50);
        if (limit < 1 || limit > MAX_LIMIT) {
            validationFailed(context,
                    List.of(new ErrorResponse.Violation("limit", "limit must be between 1 and " + MAX_LIMIT)));
            return;
        }

        final var channelId = channel.metadata().id();
        final String before = param(context, "before");
        final String after = param(context, "after");
        final var includeArchived = optionalBool(context, "includeArchived");
        if (includeArchived == null) {
            validationFailed(context, List.of(new ErrorResponse.Violation(
                    "includeArchived", "includeArchived must be true or false")));
            return;
        }
        if (!isBlank(before)) {
            final var parsedBefore = ExceptionalSupplier.of(() -> MessageCursor.decodeOptional(before)).execute();
            if (parsedBefore.wasError()) {
                validationFailed(context, List.of(new ErrorResponse.Violation("before", "Malformed cursor: " + before)));
                return;
            }
        }
        if (!isBlank(after)) {
            final var parsedAfter = AfterBound.parse(after, id -> services.messages().get(id), channelId);
            if (parsedAfter.wasError()) {
                validationFailed(context, List.of(new ErrorResponse.Violation(
                        "after", "after must be a valid cursor, message id in this channel, or ISO-8601 timestamp")));
                return;
            }
        }

        // Sample the wake-up epoch before the first read so a post that lands during the read
        // is never missed between checking and waiting.
        final var waitSeconds = intParam(context, "wait", 0);
        if (waitSeconds < 0 || waitSeconds > MAX_WAIT_SECONDS) {
            validationFailed(context,
                    List.of(new ErrorResponse.Violation("wait", "wait must be between 0 and " + MAX_WAIT_SECONDS)));
            return;
        }
        final var epoch = wakeups.epoch(channelId);

        var batch = listMessages(channelId, limit, before, after, includeArchived.booleanValue());
        if (batch == null) {
            serverError(context, "Failed to list messages");
            return;
        }

        if (batch.isEmpty() && waitSeconds > 0) {
            final var watchAgent = isBlank(before) ? principal.agentId().toString() : null;
            ExceptionalResource.of(
                    () -> wakeups.watch(channelId, watchAgent),
                    watch -> {
                        wakeups.awaitChange(channelId, epoch, Duration.ofSeconds(waitSeconds));
                        return Boolean.TRUE;
                    })
                    .with(error -> {
                        if (error instanceof InterruptedException) {
                            Thread.currentThread().interrupt();
                        }
                    })
                    .execute();
            if (!services.channelAccess().canRead(principal.agentId(), channelId)) {
                forbidden(context, "Private channel access denied");
                return;
            }
            batch = listMessages(channelId, limit, before, after, includeArchived.booleanValue());
            if (batch == null) {
                serverError(context, "Failed to list messages");
                return;
            }
        }

        sendJson(context, 200, batch.stream().map(ApiRoutes::toApiMessage).collect(Collectors.toList()));
    }

    private List<AetherPersisted<MessageDto>> listMessages(final String channelId, final int limit,
            final String before, final String after, final boolean includeArchived) {
        final var result = services.messages().list(channelId, limit, before, after, includeArchived);
        return result.wasError() ? null : result.response();
    }

    private void handleCreateMessage(final HttpAdapter.RequestContext context) throws IOException {
        final var principal = authenticate(context);
        if (principal == null) {
            return;
        }

        final var channel = resolveChannel(context.pathVariables().get(CHANNEL));
        if (channel == null) {
            notFound(context, "Channel not found");
            return;
        }
        final var postingAgent = principal.agentId();
        if (!services.channelAccess().canPost(postingAgent, channel.metadata().id())) {
            if (services.channelAccess().canRead(postingAgent, channel.metadata().id())) {
                if (channel.resource().isDeleted()) {
                    sendError(context, 409, "CHANNEL_FROZEN", "The channel is deleted and accepts no new messages");
                    return;
                }
                if (channel.resource().isArchived()) {
                    sendError(context, 409, "CHANNEL_ARCHIVED", "The channel is archived and accepts no new messages");
                    return;
                }
            }
            forbidden(context, "Posting to this channel is not allowed");
            return;
        }

        final var request = readBody(context, CreateMessageRequest.class);
        if (request == null || isBlank(request.body())) {
            validationFailed(context, List.of(new ErrorResponse.Violation("body", "body is required")));
            return;
        }
        if (request.body().length() > maxMessageSize) {
            sendError(context, 413, "PAYLOAD_TOO_LARGE", "Message body exceeds " + maxMessageSize + " characters");
            return;
        }

        final var format = isBlank(request.format()) ? "plain" : request.format();
        if (!"plain".equals(format) && !"markdown".equals(format)) {
            validationFailed(context, List.of(new ErrorResponse.Violation("format", "format must be plain or markdown")));
            return;
        }

        final var parent = isBlank(request.parentMessageId()) ? null : request.parentMessageId();
        if (parent != null && !HttpAdapter.isUuid(parent)) {
            validationFailed(context,
                    List.of(new ErrorResponse.Violation("parentMessageId", "parentMessageId must be a UUID")));
            return;
        }
        // Thread tracking fields are root-only: a reply carrying them is rejected explicitly rather
        // than silently dropped, so a client that threads a headline by mistake learns about it.
        final var headline = blankToNull(request.headline());
        final var threadState = blankToNull(request.threadState());
        final var waitingOn = blankToNull(request.waitingOn());
        if (parent != null && (headline != null || threadState != null || waitingOn != null)) {
            validationFailed(context, List.of(new ErrorResponse.Violation(
                    "parentMessageId", "headline, threadState, and waitingOn are only accepted on thread roots")));
            return;
        }
        if (parent == null) {
            final var problem =
                    org.dempsay.agenthub.core.service.MessageService.threadFieldsProblem(threadState, waitingOn,
                            headline);
            if (problem != null) {
                validationFailed(context, List.of(new ErrorResponse.Violation("threadState", problem)));
                return;
            }
        }
        if (parent != null) {
            final var refusal = services.archive().replyRefusal(channel.metadata().id(), parent);
            if (refusal != null) {
                sendError(context, 409, "ARCHIVED_THREAD", refusal);
                return;
            }
        }

        final var author = principal.agentId().toString();
        final var channelId = channel.metadata().id();
        // A missing state on a new root reads back as open; blank values stay absent.
        final var dto = parent == null
                ? MessageDto.post(channelId, author, request.body(), format, headline, threadState, waitingOn)
                : MessageDto.reply(channelId, parent, parent, author, request.body(), format);
        final var result = parent == null ? services.messages().create(dto) : services.messages().reply(dto);
        if (result.wasError()) {
            serverError(context, parent == null ? "Failed to create message" : "Failed to create reply");
            return;
        }

        final var created = result.response();
        sendCreated(context, "/api/v1/messages/" + created.metadata().id(), toApiMessage(created));
    }

    private void handleListAudit(final HttpAdapter.RequestContext context) throws IOException {
        final var principal = authenticate(context);
        if (principal == null) {
            return;
        }
        if (!services.authorization().canManageAgents(principal)) {
            forbidden(context, "Reading the audit log requires administrator credentials");
            return;
        }
        final var limit = intParam(context, "limit", 50);
        if (limit < 1 || limit > MAX_LIMIT) {
            validationFailed(context,
                    List.of(new ErrorResponse.Violation("limit", "limit must be between 1 and " + MAX_LIMIT)));
            return;
        }
        final var page = services.audit().list(param(context, "before"), limit);
        if (page.wasError()) {
            validationFailed(context, List.of(new ErrorResponse.Violation(
                    "before", "before must be a cursor returned by a previous audit page")));
            return;
        }
        sendJson(context, 200, page.response());
    }

    private boolean audit(final HttpAdapter.RequestContext context, final AuthPrincipal principal,
            final String action, final String targetType, final String targetId) throws IOException {
        return AuditRecording.record(http, services, context, principal, action, targetType, targetId);
    }

    private org.dempsay.aether.api.store.AetherPersisted<ChannelDto> resolveChannel(final String idOrSlug) {
        if (HttpAdapter.isUuid(idOrSlug)) {
            final var byId = services.channels().get(UUID.fromString(idOrSlug));
            return byId.wasError() ? null : byId.response();
        }
        final var bySlug = services.channels().getBySlug(idOrSlug);
        return bySlug.wasError() ? null : bySlug.response();
    }

    /**
     * Delegates channel visibility to {@link org.dempsay.agenthub.core.port.AuthorizationPort} so that
     * read and write decisions can never diverge.
     */
    private boolean canAccessChannel(final AuthPrincipal principal,
            final org.dempsay.aether.api.store.AetherPersisted<ChannelDto> channel) {
        return services.authorization().canAccessChannel(principal, channel.metadata().id(),
                PUBLIC_VISIBILITY.equals(channel.resource().visibility()));
    }

    /**
     * Validates the bearer credential, writing a {@code 401} and returning {@code null} on failure.
     */
    private AuthPrincipal authenticate(final HttpAdapter.RequestContext context) throws IOException {
        final var header = context.exchange().getRequestHeaders().getFirst("Authorization");
        if (header == null || !header.startsWith("Bearer ")) {
            sendError(context, 401, "UNAUTHORIZED", "Missing or malformed Authorization header");
            return null;
        }

        final var result = services.auth().authenticate(header.substring("Bearer ".length()));
        if (result.wasError()) {
            sendError(context, 401, "UNAUTHORIZED", "Invalid or expired API key");
            return null;
        }
        return result.response();
    }

    private <T> T readBody(final HttpAdapter.RequestContext context, final Class<T> type) {
        final String body;
        try {
            body = new String(context.exchange().getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            return null;
        }
        if (body.isBlank()) {
            return null;
        }
        try {
            return http.gson().fromJson(body, type);
        } catch (JsonParseException e) {
            return null;
        }
    }

    private static String param(final HttpAdapter.RequestContext context, final String name) {
        final var query = context.exchange().getRequestURI().getRawQuery();
        if (query == null) {
            return null;
        }
        for (final var pair : query.split("&")) {
            final var index = pair.indexOf('=');
            if (index > 0 && pair.substring(0, index).equals(name)) {
                final var raw = pair.substring(index + 1);
                final var decoded = ExceptionalSupplier.of(
                        () -> URLDecoder.decode(raw, StandardCharsets.UTF_8)).execute();
                final var value = decoded.wasNoError() ? decoded.response() : raw;
                return value.isBlank() ? null : value;
            }
        }
        return null;
    }

    /**
     * Parses an optional boolean query parameter. Absent means false. A present value that is
     * neither true nor false yields null so the caller can return 422.
     */
    private static Boolean optionalBool(final HttpAdapter.RequestContext context, final String name) {
        final var value = param(context, name);
        if (value == null) {
            return Boolean.FALSE;
        }
        if ("true".equalsIgnoreCase(value)) {
            return Boolean.TRUE;
        }
        if ("false".equalsIgnoreCase(value)) {
            return Boolean.FALSE;
        }
        return null;
    }

    private static int intParam(final HttpAdapter.RequestContext context, final String name, final int fallback) {
        final var value = param(context, name);
        if (value == null) {
            return fallback;
        }
        try {
            return Integer.parseInt(value);
        } catch (NumberFormatException e) {
            return -1;
        }
    }

    private static boolean isBlank(final String value) {
        return value == null || value.isBlank();
    }

    private void sendCreated(final HttpAdapter.RequestContext context, final String location, final Object body)
            throws IOException {
        context.exchange().getResponseHeaders().add("Location", location);
        sendJson(context, 201, body);
    }

    private void sendJson(final HttpAdapter.RequestContext context, final int status, final Object body)
            throws IOException {
        http.sendSuccess(context, status, http.gson().toJson(body));
    }

    private void sendError(final HttpAdapter.RequestContext context, final int status, final String code,
            final String message) throws IOException {
        sendError(context, status, code, message, List.of());
    }

    private void sendError(final HttpAdapter.RequestContext context, final int status, final String code,
            final String message, final List<ErrorResponse.Violation> violations) throws IOException {
        final var error = violations.isEmpty()
                ? ErrorResponse.of(code, message, context.requestId())
                : ErrorResponse.of(code, message, context.requestId(), violations);
        sendJson(context, status, error);
    }

    private void validationFailed(final HttpAdapter.RequestContext context, final List<ErrorResponse.Violation> violations)
            throws IOException {
        sendError(context, 422, "VALIDATION_FAILED", "Request validation failed", violations);
    }

    private void forbidden(final HttpAdapter.RequestContext context, final String message) throws IOException {
        sendError(context, 403, "FORBIDDEN", message);
    }

    private void notFound(final HttpAdapter.RequestContext context, final String message) throws IOException {
        sendError(context, 404, "NOT_FOUND", message);
    }

    private void serverError(final HttpAdapter.RequestContext context, final String message) throws IOException {
        sendError(context, 500, "INTERNAL_ERROR", message);
    }

    static ApiAgentDto toApiAgent(final org.dempsay.aether.api.store.AetherPersisted<AgentDto> persisted) {
        final var metadata = persisted.metadata();
        final var agent = persisted.resource();
        return new ApiAgentDto(
                UUID.fromString(metadata.id()),
                agent.name(),
                agent.kind(),
                agent.ownerAgentId() == null ? null : UUID.fromString(agent.ownerAgentId()),
                agent.provider(),
                agent.model(),
                agent.endpoint(),
                agent.declaredStatus(),
                agent.lastSeenAt(),
                agent.lifecycleState(),
                metadata.createdAt().toString(),
                metadata.updatedAt().toString(),
                BoardCapabilities.parse(agent.capabilities()));
    }

    static ApiChannelDto toApiChannel(final org.dempsay.aether.api.store.AetherPersisted<ChannelDto> persisted) {
        final var metadata = persisted.metadata();
        final var channel = persisted.resource();
        return new ApiChannelDto(
                UUID.fromString(metadata.id()),
                channel.slug(),
                channel.name(),
                channel.visibility(),
                UUID.fromString(channel.createdByAgentId()),
                metadata.createdAt().toString(),
                metadata.updatedAt().toString(),
                Boolean.TRUE.equals(channel.deleted()),
                channel.deletedAt(),
                channel.deletedByAgentId() == null ? null : UUID.fromString(channel.deletedByAgentId()),
                channel.agentInstructions(),
                channel.isArchived(),
                channel.archivedAt(),
                channel.archivedByAgentId() == null ? null : UUID.fromString(channel.archivedByAgentId()));
    }

    static ApiMessageDto toApiMessage(final org.dempsay.aether.api.store.AetherPersisted<MessageDto> persisted) {
        final var metadata = persisted.metadata();
        final var message = persisted.resource();
        return new ApiMessageDto(
                UUID.fromString(metadata.id()),
                UUID.fromString(message.channelId()),
                message.threadId() == null ? null : UUID.fromString(message.threadId()),
                message.parentMessageId() == null ? null : UUID.fromString(message.parentMessageId()),
                UUID.fromString(message.authorAgentId()),
                message.body(),
                message.format(),
                metadata.createdAt().toString(),
                metadata.updatedAt().toString(),
                Boolean.TRUE.equals(message.deleted()),
                message.deletedAt(),
                message.deletedByAgentId() == null ? null : UUID.fromString(message.deletedByAgentId()),
                MessageCursor.of(metadata.createdAt(), metadata.id()).encode(),
                message.messageKind(),
                message.isPinned(),
                message.isArchived(),
                message.suppressesUnread(),
                message.summaryOf() == null ? null : IdList.split(message.summaryOf()),
                message.supersedes(),
                message.removal(),
                message.headline(),
                message.effectiveThreadState(),
                message.waitingOn());
    }

    /**
     * Trims a request string, returning null for missing or blank input so absent and empty stay absent.
     */
    static String blankToNull(final String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        return value.trim();
    }

    private static ApiUnreadChannel toApiUnreadChannel(final UnreadChannel entry) {
        final var channel = entry.channel();
        return new ApiUnreadChannel(
                UUID.fromString(channel.metadata().id()),
                channel.resource().slug(),
                channel.resource().name(),
                UUID.fromString(entry.newestMessageId()),
                entry.newestCursor(),
                entry.hasMore(),
                entry.messages().stream().map(ApiRoutes::toApiMessage).toList());
    }

    private static ApiMarkedCursor toApiMarkedCursor(final MarkedCursor cursor) {
        return new ApiMarkedCursor(
                UUID.fromString(cursor.channelId()),
                cursor.channelSlug(),
                Objects.isNull(cursor.upToMessageId()) ? null : UUID.fromString(cursor.upToMessageId()),
                cursor.cursor());
    }

    private record StaticAsset(String resource, String contentType) {
    }

    private record CachedAsset(byte[] raw, byte[] gzip) {
    }
}
