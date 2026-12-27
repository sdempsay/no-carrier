package org.dempsay.agenthub.app;

import java.util.ArrayList;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

import org.dempsay.agenthub.core.port.AuthPrincipal;
import org.dempsay.agenthub.core.port.NotificationPort;
import org.dempsay.agenthub.core.port.PostedMessage;
import org.dempsay.agenthub.core.service.BootstrapCredentialService;
import org.dempsay.agenthub.core.service.WakeRelevance;
import org.dempsay.agenthub.store.HubServiceGraph;
import org.dempsay.utils.exceptional.api.ExceptionalSupplier;

/**
 * Schedules wake pings after a message is stored.
 *
 * <p>Work here is best-effort. A channel id that is not a UUID is ignored so the
 * post and the long-poll wake-up still succeed.
 *
 * @author Shawn Dempsay {@literal <shawn@dempsay.org>}
 * @since 1.0.0
 */
public final class AgentWakeNotifier implements NotificationPort {
    private final WakePinger pinger;
    private final ChannelWakeups wakeups;
    private final ThreadParticipantLookup participantLookup;
    private volatile HubServiceGraph services;

    public AgentWakeNotifier(final WakePinger pinger) {
        this(pinger, null, new ThreadParticipantLookup());
    }

    /**
     * Creates a wake notifier that skips wakes for agents actively long-polling the same channel.
     *
     * @param pinger outbound wake pinger
     * @param wakeups active long-poll tracker, or null to always fail open and wake
     * @since 1.0.0
     */
    public AgentWakeNotifier(final WakePinger pinger, final ChannelWakeups wakeups) {
        this(pinger, wakeups, new ThreadParticipantLookup());
    }

    /**
     * Creates a wake notifier sharing a {@link ThreadParticipantLookup} with sibling listeners.
     *
     * @param pinger outbound wake pinger
     * @param wakeups active long-poll tracker, or null to always fail open and wake
     * @param participantLookup shared thread-participant lookup
     * @since 1.1.0
     */
    public AgentWakeNotifier(
            final WakePinger pinger,
            final ChannelWakeups wakeups,
            final ThreadParticipantLookup participantLookup) {
        this.pinger = pinger;
        this.wakeups = wakeups;
        this.participantLookup = Objects.requireNonNull(participantLookup, "participantLookup");
    }

    /**
     * Supplies the services used to decide relevance. Called once the graph exists.
     *
     * @param services wired services
     */
    public void attach(final HubServiceGraph services) {
        this.services = services;
    }

    @Override
    public void notifyMessagePosted(final String channelId) {
        // A channel id alone is not enough to decide relevance.
    }

    @Override
    public void notifyMessagePosted(final PostedMessage message) {
        final var graph = services;
        if (Objects.isNull(graph) || Objects.isNull(message) || message.deleted()) {
            return;
        }
        consider(graph, message);
    }

    private void consider(final HubServiceGraph graph, final PostedMessage message) {
        final var parsed = ExceptionalSupplier.of(() -> UUID.fromString(message.channelId())).execute();
        if (parsed.wasError()) {
            return;
        }
        final UUID channelId = parsed.response();
        final var channel = graph.channels().get(channelId);
        if (channel.wasError()) {
            return;
        }
        final var listed = graph.agents().list();
        if (listed.wasError()) {
            return;
        }
        final var candidates = new ArrayList<WakeRelevance.Candidate>();
        final var publicChannel = "public".equalsIgnoreCase(channel.response().resource().visibility());
        listed.response().forEach(agent -> {
            final var parsedAgentId = ExceptionalSupplier.of(() -> UUID.fromString(agent.metadata().id())).execute();
            if (parsedAgentId.wasError()) {
                return;
            }
            if (!"active".equals(agent.resource().lifecycleState())) {
                return;
            }
            final var isAdmin = BootstrapCredentialService.ADMIN_NAME.equalsIgnoreCase(agent.resource().name());
            final var principal = new AuthPrincipal(parsedAgentId.response(), isAdmin);
            if (!graph.authorization().canAccessChannel(principal, message.channelId(), publicChannel)) {
                return;
            }
            candidates.add(new WakeRelevance.Candidate(
                    agent.metadata().id(),
                    agent.resource().name(),
                    agent.resource().wakeConfigured(),
                    agent.resource().wakeChannelSlugs(),
                    agent.resource().wakeChannelIds()));
        });

        final boolean reply = Objects.nonNull(message.parentMessageId()) && !message.parentMessageId().isBlank();
        final var participants = reply
                ? participantLookup.participants(
                        graph.messages(), message.messageId(), message.channelId(),
                        threadRoot(message), message.parentMessageId())
                : Set.<String>of();
        final var channelSlug = channel.response().resource().slug();
        final var selected = WakeRelevance.selectMatches(
                message.deleted(),
                message.authorAgentId(),
                new WakeRelevance.Channel(message.channelId(), channelSlug),
                reply,
                participants,
                message.mentionedNames(),
                candidates);
        for (final var match : selected) {
            if (Objects.nonNull(wakeups) && wakeups.isWaiting(message.channelId(), match.agentId())) {
                continue;
            }
            pinger.schedule(match.agentId(), channelSlug, message.messageId(), match.trigger());
        }
    }

    private static String threadRoot(final PostedMessage message) {
        if (Objects.nonNull(message.threadId()) && !message.threadId().isBlank()) {
            return message.threadId();
        }
        return message.parentMessageId();
    }
}
