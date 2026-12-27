package org.dempsay.agenthub.app;

import java.io.IOException;
import java.time.Clock;
import java.util.List;
import java.util.UUID;
import java.util.logging.Logger;

import org.dempsay.agenthub.app.config.AppConfig;
import org.dempsay.agenthub.app.http.ApiRoutes;
import org.dempsay.agenthub.app.http.HttpAdapter;
import org.dempsay.agenthub.app.push.VapidKeys;
import org.dempsay.agenthub.app.push.WebPushNotifier;
import org.dempsay.agenthub.app.push.WebPushSender;
import org.dempsay.agenthub.app.push.WebPushTransport;
import org.dempsay.agenthub.core.service.BootstrapCredentialService;
import org.dempsay.agenthub.store.DtoStoreDiagnostics;
import org.dempsay.agenthub.store.HubServiceFactory;
import org.dempsay.agenthub.store.HubServiceGraph;

/**
 * Wires the full hub and serves HTTP. Used by {@link AgentHubApp} and by tests
 * that need a real server on an ephemeral port.
 *
 * @author Shawn Dempsay {@literal <shawn@dempsay.org>}
 * @since 1.0.0
 */
public final class HubRuntime implements AutoCloseable {
    private static final Logger LOG = Logger.getLogger(HubRuntime.class.getName());

    private final AppConfig config;
    private final HttpAdapter http;
    private final String bootstrapAdminKey;
    private final WakePinger wakePinger;
    private final WebPushSender pushSender;
    private final HubServiceGraph graph;
    private final SseEventHub sseHub;

    private HubRuntime(final AppConfig config, final HttpAdapter http, final String bootstrapAdminKey,
            final WakePinger wakePinger, final WebPushSender pushSender, final HubServiceGraph graph,
            final SseEventHub sseHub) {
        this.graph = graph;
        this.config = config;
        this.http = http;
        this.bootstrapAdminKey = bootstrapAdminKey;
        this.wakePinger = wakePinger;
        this.pushSender = pushSender;
        this.sseHub = sseHub;
    }

    /**
     * Starts the hub, bootstrapping an administrator on an empty store.
     *
     * @param config runtime configuration
     * @return a started runtime
     * @throws IOException if the socket cannot be bound
     */
    public static HubRuntime start(final AppConfig config) throws IOException {
        return start(config, null);
    }

    /**
     * Starts the hub with an optional custom {@link WebPushTransport} (for tests).
     *
     * @param config runtime configuration
     * @param pushTransport outbound push transport, or null for the default JDK HttpClient transport
     * @return a started runtime
     * @throws IOException if the socket cannot be bound
     */
    static HubRuntime start(final AppConfig config, final WebPushTransport pushTransport) throws IOException {
        final HttpAdapter http = new HttpAdapter(config.port(), config.bindAddress());
        if (config.apiProxyBaseUrl() != null) {
            http.setApiProxyBaseUrl(config.apiProxyBaseUrl(), config.apiProxyTimeoutSeconds(),
                    config.apiProxyMaxBodyBytes());
        }
        final var wakeups = new ChannelWakeups();
        final var pinger = new WakePinger();
        final var participantLookup = new ThreadParticipantLookup();
        final var notifier = new AgentWakeNotifier(pinger, wakeups, participantLookup);
        final var vapidKeys = new VapidKeys(config.persistent() ? config.dataDir() : null, null);
        final var pushSender = pushTransport == null
                ? new WebPushSender(vapidKeys)
                : new WebPushSender(vapidKeys, pushTransport, Clock.systemUTC());
        final var pushNotifier = new WebPushNotifier(pushSender, participantLookup);
        final var sseHub = new SseEventHub();
        final var graph = HubServiceFactory.create(config.persistent(), config.dataDir(),
                config.pbkdf2Iterations(),
                new CompositeNotificationPort(notifier, pushNotifier, new WakeupNotificationPort(wakeups), sseHub));
        notifier.attach(graph);
        pushNotifier.attach(graph);
        pushSender.attach(graph.pushSubscriptions());
        pinger.attach(graph.wakeSettings(), graph.channelAccess());
        final var migration = graph.wakeSettings().migrateChannelKeys();
        if (migration.wasError()) {
            LOG.warning("wake channel keys could not be migrated; slug-keyed entries stay readable");
            logStoreProblems(config);
        } else if (migration.response().migratedSlugs() > 0) {
            LOG.info("migrated " + migration.response().migratedSlugs() + " wake channel slugs to channel ids");
        }
        final var currentKeys = graph.credentials().migrateCurrentKeys();
        if (currentKeys.wasError()) {
            LOG.warning("credential current keys could not be migrated; the latest credential per agent "
                    + "stays unrestorable until a later start stamps it");
            logStoreProblems(config);
        } else if (currentKeys.response().intValue() > 0) {
            LOG.info("stamped the current key on " + currentKeys.response() + " credentials");
        }

        final var adminExists = graph.bootstrap().adminExists();
        if (adminExists.wasError()) {
            pushSender.close();
            pinger.close();
            http.close();
            throw new IllegalStateException(storeFailure(config, "Unable to read the agent store"));
        }

        String adminKey = null;
        if (!adminExists.response()) {
            final var seed = config.adminKeySeed();
            if (seed != null) {
                adminKey = seed;
                LOG.info("seeding the administrator key from the environment because the store is fresh");
            } else {
                adminKey = UUID.randomUUID().toString().replace("-", "");
            }
            if (graph.bootstrap().initializeAdmin(BootstrapCredentialService.ADMIN_NAME, adminKey).wasError()) {
                pushSender.close();
                pinger.close();
                http.close();
                throw new IllegalStateException(
                        storeFailure(config, "Unable to bootstrap the administrator credential"));
            }
        } else if (config.adminKeySeed() != null) {
            LOG.warning("an administrator already exists; ignoring the environment-supplied"
                    + " administrator key and keeping the existing key");
        }

        final var routes = new ApiRoutes(http, graph, config.maxMessageSize(), wakeups, pinger, config.mcpJar(),
                config.apiProxyBaseUrl());
        routes.setSseHub(sseHub);
        routes.setVapidKeys(vapidKeys);
        routes.register();
        http.start();
        return new HubRuntime(config, http, adminKey, pinger, pushSender, graph, sseHub);
    }

    HubServiceGraph graph() {
        return graph;
    }

    /**
     * Logs every DTO document the filesystem stores cannot read and returns them. Nothing
     * to report for an in-memory store: it has no files to corrupt.
     *
     * @param config runtime configuration
     * @return the unreadable documents, empty when the store is readable
     */
    private static List<DtoStoreDiagnostics.DtoFileProblem> logStoreProblems(final AppConfig config) {
        final var problems = scanProblems(config);
        for (final var problem : problems) {
            LOG.severe("unreadable DTO file " + problem.path() + ": " + problem.reason());
        }
        return problems;
    }

    /**
     * Scans the filesystem store for unreadable DTO documents. Nothing to report for an
     * in-memory store: it has no files to corrupt.
     *
     * @param config runtime configuration
     * @return the unreadable documents, empty when the store is readable
     */
    private static List<DtoStoreDiagnostics.DtoFileProblem> scanProblems(final AppConfig config) {
        if (!config.persistent()) {
            return List.of();
        }
        return DtoStoreDiagnostics.scan(config.dataDir());
    }

    /**
     * Folds the unreadable DTO documents into a startup failure message, so the operator
     * sees the offending file instead of a bare summary.
     *
     * @param config runtime configuration
     * @param summary what failed, in operator terms
     * @return the summary, with the first unreadable file and its reason when there is one
     */
    private static String storeFailure(final AppConfig config, final String summary) {
        final var problems = scanProblems(config);
        if (problems.isEmpty()) {
            return summary;
        }
        final var first = problems.get(0);
        final var more = problems.size() > 1 ? " (and " + (problems.size() - 1) + " more unreadable files)" : "";
        return summary + ": " + first.path() + ": " + first.reason() + more;
    }

    SseEventHub sseHub() {
        return sseHub;
    }

    public int port() {
        return http.port();
    }

    /**
     * The administrator key for a freshly bootstrapped store — either the operator's
     * seed from {@code AGENT_HUB_ADMIN_KEY} or a generated one — or {@code null} when
     * the store already had an administrator. Never log this value.
     *
     * @return the bootstrap key
     */
    public String bootstrapAdminKey() {
        return bootstrapAdminKey;
    }

    public AppConfig config() {
        return config;
    }

    @Override
    public void close() {
        http.close();
        pushSender.close();
        wakePinger.close();
    }
}
