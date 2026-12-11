package org.dempsay.agenthub.app.config;

import java.io.IOException;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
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
 * @param adminKeySeed administrator key to seed into a fresh store, or null to let the
 *        server generate one on first start. Supplied through {@code AGENT_HUB_ADMIN_KEY}
 *        or {@code AGENT_HUB_ADMIN_KEY_FILE} (a Docker-secret style file). Read only when
 *        the store has no administrator yet; otherwise ignored with a warning. Never logged
 *        or printed, and {@code toString} redacts it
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
        String adminKeySeed) {

    public static final int DEFAULT_PORT = 8080;
    public static final int DEFAULT_MAX_MESSAGE_SIZE = 16384;
    public static final int DEFAULT_HEARTBEAT_TIMEOUT_SECONDS = 300;
    public static final int DEFAULT_PBKDF2_ITERATIONS = HubDefaults.DEFAULT_PBKDF2_ITERATIONS;
    public static final int DEFAULT_API_PROXY_TIMEOUT_SECONDS = 120;
    public static final int DEFAULT_API_PROXY_MAX_BODY_BYTES = 4 * 1024 * 1024;
    public static final String LOOPBACK = "127.0.0.1";

    /** Environment variable holding a chosen administrator key for a fresh board. */
    public static final String ADMIN_KEY_ENV = "AGENT_HUB_ADMIN_KEY";

    /** Environment variable naming a file that holds the chosen administrator key. */
    public static final String ADMIN_KEY_FILE_ENV = "AGENT_HUB_ADMIN_KEY_FILE";

    /** Shortest accepted seeded administrator key; matches the CLI's minimum. */
    public static final int MIN_ADMIN_KEY_LENGTH = 16;

    public AppConfig {
        apiProxyBaseUrl = normalizeApiProxyBaseUrl(apiProxyBaseUrl);
        if (apiProxyTimeoutSeconds <= 0) {
            throw new IllegalArgumentException(
                    "apiProxyTimeoutSeconds must be positive but got: " + apiProxyTimeoutSeconds);
        }
        adminKeySeed = normalizeAdminKeySeed(adminKeySeed);
    }

    /**
     * Renders the configuration with the seeded administrator key redacted, so a
     * configuration dump cannot carry the key.
     *
     * @return string representation
     * @since 1.1.0
     */
    @Override
    public String toString() {
        return "AppConfig[dataDir=" + dataDir + ", bindAddress=" + bindAddress + ", port=" + port
                + ", maxMessageSize=" + maxMessageSize + ", heartbeatTimeoutSeconds=" + heartbeatTimeoutSeconds
                + ", pbkdf2Iterations=" + pbkdf2Iterations + ", persistent=" + persistent + ", mcpJar=" + mcpJar
                + ", apiProxyBaseUrl=" + apiProxyBaseUrl + ", apiProxyTimeoutSeconds=" + apiProxyTimeoutSeconds
                + ", adminKeySeed=" + (adminKeySeed == null ? "null" : "[set]") + "]";
    }

    private static String normalizeAdminKeySeed(final String value) {
        if (value == null) {
            return null;
        }
        final var trimmed = value.trim();
        if (trimmed.isEmpty()) {
            return null;
        }
        requireValidAdminKeySeed("adminKeySeed", trimmed);
        return trimmed;
    }

    /**
     * Validates a seeded administrator key. The value itself is never placed in the
     * message: an invalid key must not end up in a log line.
     */
    private static void requireValidAdminKeySeed(final String label, final String value) {
        if (value.length() < MIN_ADMIN_KEY_LENGTH) {
            throw new IllegalArgumentException(
                    label + " must be at least " + MIN_ADMIN_KEY_LENGTH + " characters");
        }
        for (int i = 0; i < value.length(); i++) {
            final var c = value.charAt(i);
            if (c < '!' || c > '~') {
                throw new IllegalArgumentException(
                        label + " must be printable ASCII with no spaces");
            }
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
                DEFAULT_API_PROXY_TIMEOUT_SECONDS, null);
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
                null, DEFAULT_API_PROXY_TIMEOUT_SECONDS, null);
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
                DEFAULT_API_PROXY_TIMEOUT_SECONDS, null);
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
                DEFAULT_API_PROXY_TIMEOUT_SECONDS, null);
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
                DEFAULT_API_PROXY_TIMEOUT_SECONDS, null);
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
              --help                   show this message

            The administrator key is deliberately not a command-line option, which would
            leave it in shell history. To seed a chosen key into a fresh board, set the
            env AGENT_HUB_ADMIN_KEY, or AGENT_HUB_ADMIN_KEY_FILE naming a file that holds
            the key (a Docker secret). The value is read only when the store has no
            administrator yet; an existing key is never overridden.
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
            "--api-proxy-timeout", "AGENT_HUB_API_PROXY_TIMEOUT");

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
                resolveAdminKeySeed(System.getenv(ADMIN_KEY_ENV), System.getenv(ADMIN_KEY_FILE_ENV)));
    }

    /**
     * Resolves the administrator key seed from the environment. The plain variable
     * wins when both are set; the {@code _FILE} variant names a file holding the key
     * (a Docker secret), and its trailing newline is trimmed. Blank or unset means
     * "no seed", and the server generates a key on first start. Invalid values fail
     * here, before any store is touched, with a message that never carries the key.
     *
     * @param inlineValue value of {@code AGENT_HUB_ADMIN_KEY}, or null
     * @param fileValue value of {@code AGENT_HUB_ADMIN_KEY_FILE}, or null
     * @return the trimmed seed, or null when neither is set
     * @throws IllegalArgumentException if a supplied value is invalid or unreadable
     * @since 1.1.0
     */
    static String resolveAdminKeySeed(final String inlineValue, final String fileValue) {
        if (inlineValue != null && !inlineValue.isBlank()) {
            return requireSeed(ADMIN_KEY_ENV, inlineValue.trim());
        }
        if (fileValue != null && !fileValue.isBlank()) {
            final Path path;
            try {
                path = Path.of(fileValue.trim());
            } catch (final InvalidPathException e) {
                throw new IllegalArgumentException(
                        ADMIN_KEY_FILE_ENV + " must name a usable file path but got an unusable one", e);
            }
            final String text;
            try {
                text = Files.readString(path);
            } catch (final IOException e) {
                throw new IllegalArgumentException(
                        ADMIN_KEY_FILE_ENV + " names a file that cannot be read: " + path, e);
            }
            return requireSeed(ADMIN_KEY_FILE_ENV, text.trim());
        }
        return null;
    }

    private static String requireSeed(final String label, final String value) {
        requireValidAdminKeySeed(label, value);
        return value;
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
                persistent, jar, apiProxyBaseUrl, apiProxyTimeoutSeconds, adminKeySeed);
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
                persistent, mcpJar, baseUrl, apiProxyTimeoutSeconds, adminKeySeed);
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
                persistent, mcpJar, apiProxyBaseUrl, timeoutSeconds, adminKeySeed);
    }

    /**
     * Copy with an administrator key seed for a fresh store.
     *
     * @param seed the chosen key, or null to keep generating one on first start
     * @return copy
     * @since 1.1.0
     */
    public AppConfig withAdminKeySeed(final String seed) {
        return new AppConfig(dataDir, bindAddress, port, maxMessageSize, heartbeatTimeoutSeconds, pbkdf2Iterations,
                persistent, mcpJar, apiProxyBaseUrl, apiProxyTimeoutSeconds, seed);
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
