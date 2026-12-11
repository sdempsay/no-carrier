package org.dempsay.agenthub.app.config;

import java.net.URI;
import java.nio.file.Path;
import java.util.Map;

import org.dempsay.agenthub.core.HubDefaults;

/**
 * Application configuration.
 *
 * @param dataDir persistence root; ignored when {@code persistent} is false
 * @param bindAddress loopback interface to bind
 * @param port TCP port; 0 selects an ephemeral port
 * @param maxMessageSize maximum accepted message body length
 * @param heartbeatTimeoutSeconds expected heartbeat interval
 * @param pbkdf2Iterations API key hashing cost
 * @param persistent whether stores are backed by the filesystem
 * @param mcpJar optional MCP exec jar served at {@code /agent-hub-mcp.jar}; null means 404
 * @param apiProxyBaseUrl optional base URL (for example {@code https://board.example.com}) that
 *        {@code /api/*} requests are proxied to instead of the local API; null disables proxying.
 *        Normalized: trimmed, trailing slashes removed, blank becomes null
 * @param apiProxyTimeoutSeconds upstream request timeout for proxied calls; must be positive.
 *        The default sits well above the longest board long-poll (60 seconds) so held polls
 *        complete, while a hung upstream fails instead of tying up the proxy forever
 * @param maxUnreadBytes serialized-size cap for one unread sweep response; channels that do
 *        not fit are trimmed or omitted explicitly rather than sent unbounded
 * @author Shawn Dempsay {@literal <shawn@dempsay.org>}
 * @since 1.0.0
 */
public record AppConfig(
        Path dataDir,
        String bindAddress,
        int port,
        int maxMessageSize,
        int heartbeatTimeoutSeconds,
        int pbkdf2Iterations,
        boolean persistent,
        Path mcpJar,
        String apiProxyBaseUrl,
        int apiProxyTimeoutSeconds,
        int maxUnreadBytes) {

    public static final int DEFAULT_PORT = 8080;
    public static final int DEFAULT_MAX_MESSAGE_SIZE = 16384;
    public static final int DEFAULT_HEARTBEAT_TIMEOUT_SECONDS = 300;
    public static final int DEFAULT_PBKDF2_ITERATIONS = HubDefaults.DEFAULT_PBKDF2_ITERATIONS;
    public static final int DEFAULT_API_PROXY_TIMEOUT_SECONDS = 120;
    public static final int DEFAULT_API_PROXY_MAX_BODY_BYTES = 4 * 1024 * 1024;
    public static final int DEFAULT_MAX_UNREAD_BYTES = 64 * 1024;
    public static final String LOOPBACK = "127.0.0.1";

    public AppConfig {
        apiProxyBaseUrl = normalizeApiProxyBaseUrl(apiProxyBaseUrl);
        if (apiProxyTimeoutSeconds <= 0) {
            throw new IllegalArgumentException(
                    "apiProxyTimeoutSeconds must be positive but got: " + apiProxyTimeoutSeconds);
        }
        if (maxUnreadBytes <= 0) {
            throw new IllegalArgumentException(
                    "maxUnreadBytes must be positive but got: " + maxUnreadBytes);
        }
    }

    /**
     * Largest request or response body the API proxy will buffer, in bytes. Reuses the
     * message-size setting when an operator raises it, with a floor that keeps ordinary
     * list responses (many messages) proxyable at the default message size.
     *
     * @return proxy body cap in bytes
     */
    public int apiProxyMaxBodyBytes() {
        return Math.max(DEFAULT_API_PROXY_MAX_BODY_BYTES, maxMessageSize);
    }

    private static String normalizeApiProxyBaseUrl(final String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        var url = value.trim();
        while (url.endsWith("/")) {
            url = url.substring(0, url.length() - 1);
        }
        final URI uri;
        try {
            uri = URI.create(url);
        } catch (final IllegalArgumentException e) {
            throw new IllegalArgumentException(
                    "apiProxyBaseUrl must be an http(s) base URL like https://board.example.com but got: "
                            + value, e);
        }
        final var scheme = uri.getScheme();
        if (scheme == null || !(scheme.equalsIgnoreCase("http") || scheme.equalsIgnoreCase("https"))
                || uri.getHost() == null || uri.getQuery() != null || uri.getFragment() != null) {
            throw new IllegalArgumentException(
                    "apiProxyBaseUrl must be an http(s) base URL like https://board.example.com but got: "
                            + value);
        }
        return url;
    }

    public AppConfig(final Path dataDir, final String bindAddress, final int port, final int maxMessageSize,
            final int heartbeatTimeoutSeconds, final int pbkdf2Iterations) {
        this(dataDir, bindAddress, port, maxMessageSize, heartbeatTimeoutSeconds, pbkdf2Iterations, true, null, null,
                DEFAULT_API_PROXY_TIMEOUT_SECONDS, DEFAULT_MAX_UNREAD_BYTES);
    }

    /**
     * Persistent or in-memory configuration without a published MCP jar.
     *
     * @param dataDir persistence root; ignored when {@code persistent} is false
     * @param bindAddress loopback interface to bind
     * @param port TCP port; 0 selects an ephemeral port
     * @param maxMessageSize maximum accepted message body length
     * @param heartbeatTimeoutSeconds expected heartbeat interval
     * @param pbkdf2Iterations API key hashing cost
     * @param persistent whether stores are backed by the filesystem
     * @since 1.0.0
     */
    public AppConfig(final Path dataDir, final String bindAddress, final int port, final int maxMessageSize,
            final int heartbeatTimeoutSeconds, final int pbkdf2Iterations, final boolean persistent) {
        this(dataDir, bindAddress, port, maxMessageSize, heartbeatTimeoutSeconds, pbkdf2Iterations, persistent, null,
                null, DEFAULT_API_PROXY_TIMEOUT_SECONDS, DEFAULT_MAX_UNREAD_BYTES);
    }

    /**
     * Filesystem-backed configuration rooted at {@code dataDir}.
     *
     * @param dataDir persistence root
     * @param port TCP port, or 0 for ephemeral
     * @return persistent configuration
     */
    public static AppConfig onDisk(final Path dataDir, final int port) {
        return new AppConfig(dataDir, LOOPBACK, port, DEFAULT_MAX_MESSAGE_SIZE,
                DEFAULT_HEARTBEAT_TIMEOUT_SECONDS, DEFAULT_PBKDF2_ITERATIONS, true, null, null,
                DEFAULT_API_PROXY_TIMEOUT_SECONDS, DEFAULT_MAX_UNREAD_BYTES);
    }

    /**
     * Ephemeral in-memory configuration for tests.
     *
     * @param port TCP port, or 0 for ephemeral
     * @return in-memory configuration
     */
    public static AppConfig inMemory(final int port) {
        return new AppConfig(null, LOOPBACK, port, DEFAULT_MAX_MESSAGE_SIZE,
                DEFAULT_HEARTBEAT_TIMEOUT_SECONDS, DEFAULT_PBKDF2_ITERATIONS, false, null, null,
                DEFAULT_API_PROXY_TIMEOUT_SECONDS, DEFAULT_MAX_UNREAD_BYTES);
    }

    /**
     * In-memory configuration with reduced hashing cost, for tests.
     *
     * @param port TCP port, or 0 for ephemeral
     * @return in-memory configuration
     */
    public static AppConfig inMemoryForTests(final int port) {
        return new AppConfig(null, LOOPBACK, port, DEFAULT_MAX_MESSAGE_SIZE,
                DEFAULT_HEARTBEAT_TIMEOUT_SECONDS, 1000, false, null, null,
                DEFAULT_API_PROXY_TIMEOUT_SECONDS, DEFAULT_MAX_UNREAD_BYTES);
    }

    public static final String USAGE = """
            Usage: java -jar agent-hub-app.jar [options]
              --data-dir PATH          persistence root (env AGENT_HUB_DATA_DIR)
              --bind-address ADDR       loopback interface to bind (env AGENT_HUB_BIND_ADDRESS)
              --port N                 TCP port, 0 for ephemeral (env AGENT_HUB_PORT)
              --in-memory              do not persist to disk
              --max-message-size N     maximum message body length (env AGENT_HUB_MAX_MESSAGE_SIZE)
              --heartbeat-timeout N    expected heartbeat interval (env AGENT_HUB_HEARTBEAT_TIMEOUT)
              --pbkdf2-iterations N    API key hashing cost (env AGENT_HUB_PBKDF2_ITERATIONS)
              --mcp-jar PATH           MCP exec jar served at /agent-hub-mcp.jar (env AGENT_HUB_MCP_JAR)
              --api-proxy URL          proxy /api/* to this base URL, e.g. https://board.example.com
                                     (env AGENT_HUB_API_PROXY); console and /health stay local
              --api-proxy-timeout N    upstream timeout in seconds for proxied requests (default 120;
                                     env AGENT_HUB_API_PROXY_TIMEOUT)
              --max-unread-bytes N     serialized-size cap for unread sweep responses (default 65536;
                                     env AGENT_HUB_MAX_UNREAD_BYTES)
              --help                   show this message
            """;

    private static final Map<String, String> ENV_BY_OPTION = Map.of(
            "--data-dir", "AGENT_HUB_DATA_DIR",
            "--bind-address", "AGENT_HUB_BIND_ADDRESS",
            "--port", "AGENT_HUB_PORT",
            "--max-message-size", "AGENT_HUB_MAX_MESSAGE_SIZE",
            "--heartbeat-timeout", "AGENT_HUB_HEARTBEAT_TIMEOUT",
            "--pbkdf2-iterations", "AGENT_HUB_PBKDF2_ITERATIONS",
            "--mcp-jar", "AGENT_HUB_MCP_JAR",
            "--api-proxy", "AGENT_HUB_API_PROXY",
            "--api-proxy-timeout", "AGENT_HUB_API_PROXY_TIMEOUT",
            "--max-unread-bytes", "AGENT_HUB_MAX_UNREAD_BYTES");

    /**
     * Builds configuration from command-line arguments, falling back to environment
     * variables and then to defaults. Arguments take precedence over the environment.
     *
     * @param args command-line arguments
     * @return resolved configuration
     */
    public static AppConfig fromEnvironment(final String[] args) {
        if (hasFlag(args, "--help")) {
            throw new UsageRequested();
        }
        rejectUnknownOptions(args);

        final var persistent = !hasFlag(args, "--in-memory");
        final var dataDir = persistent ? HubDefaults.resolveDataDir(argValue(args, "--data-dir")) : null;

        return new AppConfig(
                dataDir,
                resolveString(args, "--bind-address", LOOPBACK),
                resolveInt(args, "--port", DEFAULT_PORT),
                resolveInt(args, "--max-message-size", DEFAULT_MAX_MESSAGE_SIZE),
                resolveInt(args, "--heartbeat-timeout", DEFAULT_HEARTBEAT_TIMEOUT_SECONDS),
                resolveInt(args, "--pbkdf2-iterations", DEFAULT_PBKDF2_ITERATIONS),
                persistent,
                resolvePath(args, "--mcp-jar"),
                resolveString(args, "--api-proxy", null),
                resolveInt(args, "--api-proxy-timeout", DEFAULT_API_PROXY_TIMEOUT_SECONDS),
                resolveInt(args, "--max-unread-bytes", DEFAULT_MAX_UNREAD_BYTES));
    }

    /**
     * Copy with a published MCP jar path.
     *
     * @param jar file to serve at {@code /agent-hub-mcp.jar}, or null
     * @return copy
     * @since 1.0.0
     */
    public AppConfig withMcpJar(final Path jar) {
        return new AppConfig(dataDir, bindAddress, port, maxMessageSize, heartbeatTimeoutSeconds, pbkdf2Iterations,
                persistent, jar, apiProxyBaseUrl, apiProxyTimeoutSeconds, maxUnreadBytes);
    }

    /**
     * Copy with an API proxy base URL. Requests under {@code /api/*} are forwarded to this
     * base instead of the local API; the console and {@code /health} stay local.
     *
     * @param baseUrl upstream base URL such as {@code https://board.example.com}, or null to disable
     * @return copy
     * @since 1.0.0
     */
    public AppConfig withApiProxy(final String baseUrl) {
        return new AppConfig(dataDir, bindAddress, port, maxMessageSize, heartbeatTimeoutSeconds, pbkdf2Iterations,
                persistent, mcpJar, baseUrl, apiProxyTimeoutSeconds, maxUnreadBytes);
    }

    /**
     * Copy with an upstream timeout for proxied requests. Must exceed the longest long-poll
     * the board can hold (60 seconds) unless held polls may fail early.
     *
     * @param timeoutSeconds upstream request timeout in seconds; must be positive
     * @return copy
     * @since 1.0.0
     */
    public AppConfig withApiProxyTimeout(final int timeoutSeconds) {
        return new AppConfig(dataDir, bindAddress, port, maxMessageSize, heartbeatTimeoutSeconds, pbkdf2Iterations,
                persistent, mcpJar, apiProxyBaseUrl, timeoutSeconds, maxUnreadBytes);
    }

    /**
     * Copy with a serialized-size cap for unread sweep responses. Must be positive.
     *
     * @param maxUnreadBytes serialized-size cap in bytes
     * @return copy
     * @since 1.1.0
     */
    public AppConfig withMaxUnreadBytes(final int maxUnreadBytes) {
        return new AppConfig(dataDir, bindAddress, port, maxMessageSize, heartbeatTimeoutSeconds, pbkdf2Iterations,
                persistent, mcpJar, apiProxyBaseUrl, apiProxyTimeoutSeconds, maxUnreadBytes);
    }

    private static String resolveString(final String[] args, final String option, final String fallback) {
        final var value = argValue(args, option);
        if (value != null) {
            return value;
        }
        final var env = System.getenv(ENV_BY_OPTION.get(option));
        if (env != null && !env.isBlank()) {
            return env;
        }
        return fallback;
    }

    private static Path resolvePath(final String[] args, final String option) {
        final var text = resolveString(args, option, null);
        if (text == null || text.isBlank()) {
            return null;
        }
        return Path.of(text.trim());
    }

    private static int resolveInt(final String[] args, final String option, final int fallback) {
        final var text = resolveString(args, option, null);
        if (text == null) {
            return fallback;
        }
        try {
            return Integer.parseInt(text.trim());
        } catch (final NumberFormatException e) {
            throw new IllegalArgumentException(option + " expects an integer but got: " + text, e);
        }
    }

    private static String argValue(final String[] args, final String option) {
        for (int i = 0; i < args.length - 1; i++) {
            if (option.equals(args[i])) {
                return args[i + 1];
            }
        }
        return null;
    }

    private static boolean hasFlag(final String[] args, final String flag) {
        for (final var arg : args) {
            if (flag.equals(arg)) {
                return true;
            }
        }
        return false;
    }

    private static void rejectUnknownOptions(final String[] args) {
        for (int i = 0; i < args.length; i++) {
            final var arg = args[i];
            if (!arg.startsWith("--")) {
                throw new IllegalArgumentException("Unexpected argument: " + arg + "\n" + USAGE);
            }
            if ("--in-memory".equals(arg) || "--help".equals(arg)) {
                continue;
            }
            if (!ENV_BY_OPTION.containsKey(arg)) {
                throw new IllegalArgumentException("Unknown option: " + arg + "\n" + USAGE);
            }
            if (i + 1 >= args.length || args[i + 1].startsWith("--")) {
                throw new IllegalArgumentException("Missing value for " + arg + "\n" + USAGE);
            }
            i++;
        }
    }

    /** Raised when {@code --help} is supplied. */
    public static final class UsageRequested extends RuntimeException {
        private static final long serialVersionUID = 1L;

        public UsageRequested() {
            super(USAGE);
        }
    }
}
