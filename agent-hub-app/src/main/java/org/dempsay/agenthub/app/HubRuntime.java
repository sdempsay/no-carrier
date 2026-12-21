package org.dempsay.agenthub.app;

import java.io.IOException;
import java.util.UUID;
import java.util.logging.Logger;

import org.dempsay.agenthub.app.config.AppConfig;
import org.dempsay.agenthub.app.http.ApiRoutes;
import org.dempsay.agenthub.app.http.HttpAdapter;
import org.dempsay.agenthub.core.service.BootstrapCredentialService;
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
    private final HubServiceGraph graph;
    private final SseEventHub sseHub;

    private HubRuntime(final AppConfig config, final HttpAdapter http, final String bootstrapAdminKey,
            final WakePinger wakePinger, final HubServiceGraph graph, final SseEventHub sseHub) {
        this.graph = graph;
        this.config = config;
        this.http = http;
        this.bootstrapAdminKey = bootstrapAdminKey;
        this.wakePinger = wakePinger;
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
        final HttpAdapter http = new HttpAdapter(config.port(), config.bindAddress());
        if (config.apiProxyBaseUrl() != null) {
            http.setApiProxyBaseUrl(config.apiProxyBaseUrl(), config.apiProxyTimeoutSeconds(),
                    config.apiProxyMaxBodyBytes());
        }
        final var wakeups = new ChannelWakeups();
        final var pinger = new WakePinger();
        final var notifier = new AgentWakeNotifier(pinger, wakeups);
        final var sseHub = new SseEventHub();
        final var graph = HubServiceFactory.create(config.persistent(), config.dataDir(),
                config.pbkdf2Iterations(),
                new CompositeNotificationPort(notifier, new WakeupNotificationPort(wakeups), sseHub));
        notifier.attach(graph);
        pinger.attach(graph.wakeSettings(), graph.channelAccess());
        final var migration = graph.wakeSettings().migrateChannelKeys();
        if (migration.wasError()) {
            LOG.warning("wake channel keys could not be migrated; slug-keyed entries stay readable");
        } else if (migration.response().migratedSlugs() > 0) {
            LOG.info("migrated " + migration.response().migratedSlugs() + " wake channel slugs to channel ids");
        }
        final var currentKeys = graph.credentials().migrateCurrentKeys();
        if (currentKeys.wasError()) {
            LOG.warning("credential current keys could not be migrated; the latest credential per agent "
                    + "stays unrestorable until a later start stamps it");
        } else if (currentKeys.response().intValue() > 0) {
            LOG.info("stamped the current key on " + currentKeys.response() + " credentials");
        }

        String adminKey = null;
        if (!graph.bootstrap().adminExists()) {
            final var seed = config.adminKeySeed();
            if (seed != null) {
                adminKey = seed;
                LOG.info("seeding the administrator key from the environment because the store is fresh");
            } else {
                adminKey = UUID.randomUUID().toString().replace("-", "");
            }
            if (graph.bootstrap().initializeAdmin(BootstrapCredentialService.ADMIN_NAME, adminKey).wasError()) {
                pinger.close();
                http.close();
                throw new IllegalStateException("Unable to bootstrap the administrator credential");
            }
        } else if (config.adminKeySeed() != null) {
            LOG.warning("an administrator already exists; ignoring the environment-supplied"
                    + " administrator key and keeping the existing key");
        }

        final var routes = new ApiRoutes(http, graph, config.maxMessageSize(), wakeups, pinger, config.mcpJar(),
                config.apiProxyBaseUrl());
        routes.setSseHub(sseHub);
        routes.register();
        http.start();
        return new HubRuntime(config, http, adminKey, pinger, graph, sseHub);
    }

    HubServiceGraph graph() {
        return graph;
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
        wakePinger.close();
    }
}
