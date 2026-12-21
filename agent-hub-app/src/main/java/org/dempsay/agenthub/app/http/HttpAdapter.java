package org.dempsay.agenthub.app.http;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;
import com.sun.net.httpserver.HttpServer;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * HTTP server with path-template routing, request ids, and structured errors.
 *
 * <p>Route templates use {@code {name}} segments, for example
 * {@code /api/v1/channels/{channel}/messages}.
 *
 * @author Shawn Dempsay {@literal <shawn@dempsay.org>}
 * @since 1.0.0
 */
public final class HttpAdapter implements AutoCloseable {
    private static final String REQUEST_ID_HEADER = "X-Request-Id";
    private static final String CONTENT_TYPE_JSON = "application/json";
    private static final Set<String> PROXY_HOP_BY_HOP_HEADERS = Set.of(
            "connection", "content-length", "expect", "host", "keep-alive", "proxy-authenticate",
            "proxy-authorization", "te", "trailer", "trailers", "transfer-encoding", "upgrade");

    private final HttpServer server;
    private final Gson gson;
    private final ExecutorService executor;
    private final List<Route> routes = new CopyOnWriteArrayList<>();
    private static final int DEFAULT_PROXY_TIMEOUT_SECONDS = 120;
    private static final int DEFAULT_PROXY_MAX_BODY_BYTES = 4 * 1024 * 1024;

    private volatile URI apiProxyBase;
    private volatile HttpClient apiProxyClient;
    private volatile int apiProxyTimeoutSeconds = DEFAULT_PROXY_TIMEOUT_SECONDS;
    private volatile int apiProxyMaxBodyBytes = DEFAULT_PROXY_MAX_BODY_BYTES;

    /**
     * Per-request state handed to a route handler.
     *
     * @param exchange the live exchange
     * @param requestId the echoed or minted request id
     * @param pathVariables values captured from the route template
     * @param response guard ensuring exactly one response is written for this request
     */
    public record RequestContext(HttpExchange exchange, String requestId, Map<String, String> pathVariables,
            ResponseGuard response) {
    }

    /**
     * Claims the single right to write a response for one request.
     *
     * <p>{@link HttpExchange} attributes are shared across exchanges on the same
     * server, so per-request state must never be kept there.
     */
    public static final class ResponseGuard {
        private final AtomicBoolean responded = new AtomicBoolean();

        boolean claim() {
            return responded.compareAndSet(false, true);
        }
    }

    /**
     * Route handler. May throw to abort with a {@code 500}.
     */
    @FunctionalInterface
    public interface RouteHandler {
        void handle(RequestContext context) throws IOException;
    }

    public HttpAdapter(final int port, final String bindAddress) throws IOException {
        this.server = HttpServer.create(new InetSocketAddress(bindAddress, port), 0);
        this.gson = new GsonBuilder().create();
        this.executor = Executors.newVirtualThreadPerTaskExecutor();
        this.server.setExecutor(executor);
        this.server.createContext("/", new RouterHandler());
    }

    public void get(final String template, final RouteHandler handler) {
        add("GET", template, handler);
    }

    public void post(final String template, final RouteHandler handler) {
        add("POST", template, handler);
    }

    public void put(final String template, final RouteHandler handler) {
        add("PUT", template, handler);
    }

    public void patch(final String template, final RouteHandler handler) {
        add("PATCH", template, handler);
    }

    public void delete(final String template, final RouteHandler handler) {
        add("DELETE", template, handler);
    }

    public void start() {
        server.start();
    }

    /**
     * Returns the port actually bound, which differs from the requested port when 0 was used.
     *
     * @return the bound port
     */
    public int port() {
        return server.getAddress().getPort();
    }

    public Gson gson() {
        return gson;
    }

    /**
     * Forwards unmatched {@code /api/*} requests to the given base URL instead of answering
     * 404. Registered routes still win, so a proxy board should skip its local API routes
     * (see {@code ApiRoutes}). A null or blank value disables proxying.
     *
     * @param baseUrl upstream base such as {@code https://board.example.com}
     */
    public void setApiProxyBaseUrl(final String baseUrl) {
        setApiProxyBaseUrl(baseUrl, DEFAULT_PROXY_TIMEOUT_SECONDS, DEFAULT_PROXY_MAX_BODY_BYTES);
    }

    /**
     * {@link #setApiProxyBaseUrl(String)} with explicit upstream safeguards: a request
     * timeout (which must exceed the longest upstream long-poll) and a body-size cap
     * applied to both directions, since proxied bodies are buffered in memory.
     *
     * @param baseUrl upstream base such as {@code https://board.example.com}
     * @param timeoutSeconds upstream request timeout in seconds; non-positive means the default
     * @param maxBodyBytes largest buffered body in either direction; non-positive means the default
     */
    public void setApiProxyBaseUrl(final String baseUrl, final int timeoutSeconds, final int maxBodyBytes) {
        if (baseUrl == null || baseUrl.isBlank()) {
            apiProxyBase = null;
            apiProxyClient = null;
            return;
        }
        var url = baseUrl.trim();
        while (url.endsWith("/")) {
            url = url.substring(0, url.length() - 1);
        }
        final URI uri;
        try {
            uri = URI.create(url);
        } catch (final IllegalArgumentException e) {
            throw new IllegalArgumentException("API proxy base URL is not valid: " + baseUrl, e);
        }
        final var scheme = uri.getScheme();
        if (scheme == null || !(scheme.equalsIgnoreCase("http") || scheme.equalsIgnoreCase("https"))
                || uri.getHost() == null) {
            throw new IllegalArgumentException("API proxy base URL must be an http(s) URL with a host: " + baseUrl);
        }
        apiProxyBase = uri;
        apiProxyTimeoutSeconds = timeoutSeconds > 0 ? timeoutSeconds : DEFAULT_PROXY_TIMEOUT_SECONDS;
        apiProxyMaxBodyBytes = maxBodyBytes > 0 ? maxBodyBytes : DEFAULT_PROXY_MAX_BODY_BYTES;
        apiProxyClient = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(Math.min(10, apiProxyTimeoutSeconds)))
                .build();
    }

    /**
     * The configured API proxy base URL, or null when proxying is disabled.
     *
     * @return normalized base URL string
     */
    public String apiProxyBaseUrl() {
        return apiProxyBase == null ? null : apiProxyBase.toString();
    }

    /**
     * Writes a JSON response. A second write for the same request is ignored.
     *
     * @param context target request context
     * @param status HTTP status
     * @param body serialized body
     * @throws IOException on transport failure
     */
    public void sendSuccess(final RequestContext context, final int status, final String body) throws IOException {
        final var bytes = body.getBytes(StandardCharsets.UTF_8);
        if (!context.response().claim()) {
            return;
        }
        context.exchange().getResponseHeaders().set("Content-Type", CONTENT_TYPE_JSON);
        context.exchange().sendResponseHeaders(status, bytes.length);
        try (OutputStream os = context.exchange().getResponseBody()) {
            os.write(bytes);
        }
    }

    @Override
    public void close() {
        server.stop(0);
        executor.shutdownNow();
    }

    private void add(final String method, final String template, final RouteHandler handler) {
        routes.add(new Route(method, split(template), handler));
    }

    /**
     * Buffered /api proxy: forwards method, path, query, headers (Authorization included) and
     * body to the configured base, then replays status, headers and body. Bodies are capped
     * (see {@link #setApiProxyBaseUrl(String, int, int)}) and the upstream call times out so a
     * hung upstream cannot tie up the proxy forever; the timeout must exceed the longest
     * upstream long-poll. Any client-supplied forwarded headers are replaced with this
     * proxy's own observations rather than appended to.
     */
    private void handleProxy(final RequestContext context) throws IOException {
        final var exchange = context.exchange();
        final var requestUri = exchange.getRequestURI();
        final var target = apiProxyBase.toString() + requestUri.getRawPath()
                + (requestUri.getRawQuery() == null ? "" : "?" + requestUri.getRawQuery());
        final var accept = exchange.getRequestHeaders().getFirst("Accept");
        if (exchange.getRequestMethod().equals("GET")
                && (accept != null && accept.contains("text/event-stream")
                        || "/api/v1/events".equals(requestUri.getPath()))) {
            // An SSE stream never ends on its own, so the buffered path below could only wait
            // for the timeout; stream it through instead (see handleProxyStream). The events
            // path is detected defensively too: sse.js sends `Accept: */*` by default, so an
            // Accept-only check would miss the console's stream through a proxy board.
            handleProxyStream(context, target);
            return;
        }
        final var requestBody = readCapped(exchange.getRequestBody(), apiProxyMaxBodyBytes);
        if (requestBody == null) {
            sendError(context, 413, "API_PROXY_PAYLOAD_TOO_LARGE",
                    "Request body exceeds the proxy limit of " + apiProxyMaxBodyBytes + " bytes",
                    context.requestId());
            return;
        }
        final var bodiless = exchange.getRequestMethod().equals("GET") || exchange.getRequestMethod().equals("HEAD");
        final var builder = HttpRequest.newBuilder(URI.create(target))
                .timeout(Duration.ofSeconds(apiProxyTimeoutSeconds))
                .method(exchange.getRequestMethod(), bodiless
                        ? HttpRequest.BodyPublishers.noBody()
                        : HttpRequest.BodyPublishers.ofByteArray(requestBody));
        copyProxyRequestHeaders(exchange, builder);
        final HttpResponse<InputStream> upstream;
        try {
            upstream = apiProxyClient.send(builder.build(), HttpResponse.BodyHandlers.ofInputStream());
        } catch (final InterruptedException e) {
            Thread.currentThread().interrupt();
            sendError(context, 502, "API_PROXY_ERROR", "Upstream API request interrupted", context.requestId());
            return;
        } catch (final IOException e) {
            sendError(context, 502, "API_PROXY_ERROR",
                    "Upstream API unavailable at " + apiProxyBase + ": " + e.getMessage(), context.requestId());
            return;
        }
        final byte[] body;
        final var upstreamBody = upstream.body();
        try (upstreamBody) {
            body = readCapped(upstreamBody, apiProxyMaxBodyBytes);
        } catch (final IOException e) {
            sendError(context, 502, "API_PROXY_ERROR",
                    "Upstream API response could not be read: " + e.getMessage(), context.requestId());
            return;
        }
        if (body == null) {
            sendError(context, 502, "API_PROXY_ERROR",
                    "Upstream response exceeds the proxy limit of " + apiProxyMaxBodyBytes + " bytes",
                    context.requestId());
            return;
        }
        if (!context.response().claim()) {
            return;
        }
        upstream.headers().map().forEach((name, values) -> {
            final var lower = name.toLowerCase(Locale.ROOT);
            if (!PROXY_HOP_BY_HOP_HEADERS.contains(lower) && !lower.equals("content-length")) {
                values.forEach(value -> exchange.getResponseHeaders().add(name, value));
            }
        });
        final var noBody = upstream.statusCode() == 204 || upstream.statusCode() == 304
                || exchange.getRequestMethod().equals("HEAD");
        exchange.sendResponseHeaders(upstream.statusCode(), noBody ? -1 : body.length);
        if (!noBody) {
            try (final var out = exchange.getResponseBody()) {
                out.write(body);
            }
        }
    }

    private void copyProxyRequestHeaders(final HttpExchange exchange, final HttpRequest.Builder builder) {
        exchange.getRequestHeaders().forEach((name, values) -> {
            final var lower = name.toLowerCase(Locale.ROOT);
            if (!PROXY_HOP_BY_HOP_HEADERS.contains(lower)
                    && !lower.equals("x-forwarded-for") && !lower.equals("x-forwarded-proto")) {
                values.forEach(value -> builder.header(name, value));
            }
        });
        builder.header("X-Forwarded-For", exchange.getRemoteAddress().getAddress().getHostAddress());
        builder.header("X-Forwarded-Proto", "http");
    }

    /**
     * Streams an SSE response through the proxy without buffering: headers go out at once, then
     * upstream bytes are forwarded as they arrive (flushed per chunk) until either side closes.
     * No request timeout applies, because a healthy event stream stays open indefinitely; the
     * upstream keepalive comments are what prove it is still alive.
     */
    private void handleProxyStream(final RequestContext context, final String target) throws IOException {
        final var exchange = context.exchange();
        final var builder = HttpRequest.newBuilder(URI.create(target))
                .method(exchange.getRequestMethod(), HttpRequest.BodyPublishers.noBody());
        copyProxyRequestHeaders(exchange, builder);
        final HttpResponse<InputStream> upstream;
        try {
            upstream = apiProxyClient.send(builder.build(), HttpResponse.BodyHandlers.ofInputStream());
        } catch (final InterruptedException e) {
            Thread.currentThread().interrupt();
            sendError(context, 502, "API_PROXY_ERROR", "Upstream API request interrupted", context.requestId());
            return;
        } catch (final IOException e) {
            sendError(context, 502, "API_PROXY_ERROR",
                    "Upstream API unavailable at " + apiProxyBase + ": " + e.getMessage(), context.requestId());
            return;
        }
        if (!context.response().claim()) {
            upstream.body().close();
            return;
        }
        upstream.headers().map().forEach((name, values) -> {
            final var lower = name.toLowerCase(Locale.ROOT);
            if (!PROXY_HOP_BY_HOP_HEADERS.contains(lower) && !lower.equals("content-length")) {
                values.forEach(value -> exchange.getResponseHeaders().add(name, value));
            }
        });
        exchange.sendResponseHeaders(upstream.statusCode(), 0);
        try (final var upstreamBody = upstream.body(); final var out = exchange.getResponseBody()) {
            final var buffer = new byte[8192];
            int read;
            while ((read = upstreamBody.read(buffer)) != -1) {
                out.write(buffer, 0, read);
                out.flush();
            }
        } catch (final IOException e) {
            // Client went away or upstream broke mid-stream: either way the stream is over and
            // there is no structured response left to send on it.
        }
    }

    /**
     * Reads a stream fully, returning null as soon as more than {@code cap} bytes arrive
     * (the caller then rejects instead of buffering without bound).
     */
    private static byte[] readCapped(final InputStream in, final int cap) throws IOException {
        final var out = new ByteArrayOutputStream();
        final var buffer = new byte[8192];
        var total = 0;
        int read;
        while ((read = in.read(buffer)) != -1) {
            total += read;
            if (total > cap) {
                return null;
            }
            out.write(buffer, 0, read);
        }
        return out.toByteArray();
    }

    private static String[] split(final String path) {
        final var trimmed = path.startsWith("/") ? path.substring(1) : path;
        return trimmed.isEmpty() ? new String[0] : trimmed.split("/", -1);
    }

    private final class RouterHandler implements HttpHandler {
        @Override
        public void handle(final HttpExchange exchange) throws IOException {
            final var requestId = extractRequestId(exchange);
            exchange.getResponseHeaders().add(REQUEST_ID_HEADER, requestId);
            final var response = new ResponseGuard();

            try {
                final var path = exchange.getRequestURI().getPath();
                final var match = match(exchange.getRequestMethod(), split(path));
                if (match == null) {
                    final var context = new RequestContext(exchange, requestId, Map.of(), response);
                    if (apiProxyBase != null && (path.equals("/api") || path.startsWith("/api/"))) {
                        handleProxy(context);
                        return;
                    }
                    sendError(context, 404, "NOT_FOUND",
                            "No handler for " + exchange.getRequestMethod() + " " + path, requestId);
                    return;
                }

                match.route().handler()
                        .handle(new RequestContext(exchange, requestId, match.variables(), response));
            } catch (IOException e) {
                sendError(new RequestContext(exchange, requestId, Map.of(), response), 500, "INTERNAL_ERROR",
                        String.valueOf(e.getMessage()), requestId);
            }
        }

        private Match match(final String method, final String[] segments) {
            for (final var route : routes) {
                if (!route.method().equals(method)) {
                    continue;
                }
                final var variables = new LinkedHashMap<String, String>();
                if (binds(route.segments(), segments, variables)) {
                    return new Match(route, Collections.unmodifiableMap(variables));
                }
            }
            return null;
        }
    }

    private static boolean binds(final String[] template, final String[] actual, final Map<String, String> variables) {
        if (template.length != actual.length) {
            return false;
        }
        for (int i = 0; i < template.length; i++) {
            final var expected = template[i];
            if (isVariable(expected)) {
                variables.put(variableName(expected), actual[i]);
            } else if (!expected.equals(actual[i])) {
                return false;
            }
        }
        return true;
    }

    private static boolean isVariable(final String segment) {
        return segment.length() > 2 && segment.charAt(0) == '{' && segment.charAt(segment.length() - 1) == '}';
    }

    private static String variableName(final String segment) {
        return segment.substring(1, segment.length() - 1);
    }

    private String extractRequestId(final HttpExchange exchange) {
        final var clientId = exchange.getRequestHeaders().getFirst(REQUEST_ID_HEADER);
        if (clientId != null && !clientId.isBlank() && isUuid(clientId)) {
            return clientId;
        }
        return UUID.randomUUID().toString();
    }

    static boolean isUuid(final String value) {
        if (value.length() != 36) {
            return false;
        }
        try {
            return UUID.fromString(value).toString().equalsIgnoreCase(value);
        } catch (IllegalArgumentException e) {
            return false;
        }
    }

    private void sendError(final RequestContext context, final int status, final String code, final String message,
            final String requestId) throws IOException {
        sendSuccess(context, status, gson.toJson(ErrorResponse.of(code, message, requestId)));
    }

    private record Route(String method, String[] segments, RouteHandler handler) {
    }

    private record Match(Route route, Map<String, String> variables) {
    }
}
