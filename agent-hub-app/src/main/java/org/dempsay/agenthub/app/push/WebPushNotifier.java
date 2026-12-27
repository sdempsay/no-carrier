package org.dempsay.agenthub.app.push;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

import org.dempsay.aether.api.store.AetherPersisted;
import org.dempsay.agenthub.api.model.PushSubscriptionDto;
import org.dempsay.agenthub.app.ThreadParticipantLookup;
import org.dempsay.agenthub.core.port.AuthPrincipal;
import org.dempsay.agenthub.core.port.NotificationPort;
import org.dempsay.agenthub.core.port.PostedMessage;
import org.dempsay.agenthub.core.port.PushPreferences;
import org.dempsay.agenthub.core.service.BootstrapCredentialService;
import org.dempsay.agenthub.core.service.PushRelevance;
import org.dempsay.agenthub.store.HubServiceGraph;
import org.dempsay.utils.exceptional.api.ExceptionalSupplier;

/**
 * Hooks the message-post notification path to enqueue generic Web Push deliveries asynchronously.
 *
 * <p>Reuses {@link PostedMessage#mentionedNames()} (extracted by {@code WakeRules.extractMentions})
 * and a shared {@link ThreadParticipantLookup} rather than duplicating mention or thread-participant
 * scans. Respects channel read access rules on every message and never blocks message posting on
 * push I/O.
 *
 * @since 1.1.0
 */
public final class WebPushNotifier implements NotificationPort {
    private final WebPushSender sender;
    private final ThreadParticipantLookup participantLookup;
    private volatile HubServiceGraph services;

    /**
     * Creates a Web Push notifier backed by {@code sender}.
     *
     * @param sender async Web Push sender
     */
    public WebPushNotifier(final WebPushSender sender) {
        this(sender, new ThreadParticipantLookup());
    }

    /**
     * Creates a Web Push notifier backed by {@code sender} and a shared
     * {@link ThreadParticipantLookup}.
     *
     * @param sender async Web Push sender
     * @param participantLookup shared thread-participant lookup
     */
    public WebPushNotifier(final WebPushSender sender, final ThreadParticipantLookup participantLookup) {
        this.sender = Objects.requireNonNull(sender, "sender");
        this.participantLookup = Objects.requireNonNull(participantLookup, "participantLookup");
    }

    /**
     * Attaches the wired service graph once constructed.
     *
     * @param services wired service graph
     */
    public void attach(final HubServiceGraph services) {
        this.services = services;
    }

    @Override
    public void notifyMessagePosted(final String channelId) {
        // A channel id alone is not enough to classify push recipients.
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
        final var allSubs = graph.pushSubscriptions().listAll();
        if (allSubs.wasError() || allSubs.response().isEmpty()) {
            return;
        }
        final var subsByAgent = new LinkedHashMap<String, List<AetherPersisted<PushSubscriptionDto>>>();
        for (final var sub : allSubs.response()) {
            subsByAgent.computeIfAbsent(sub.resource().agentId(), k -> new ArrayList<>()).add(sub);
        }

        final var parsedChannelId = ExceptionalSupplier.of(() -> UUID.fromString(message.channelId())).execute();
        if (parsedChannelId.wasError()) {
            return;
        }
        final var channelRes = graph.channels().get(parsedChannelId.response());
        if (channelRes.wasError()) {
            return;
        }
        final var channel = channelRes.response().resource();
        if (channel.isDeleted() || channel.isArchived()) {
            return;
        }
        final var publicChannel = "public".equalsIgnoreCase(channel.visibility());

        final var candidates = new ArrayList<PushRelevance.Recipient>();
        for (final var agentIdStr : subsByAgent.keySet()) {
            final var parsedAgentId = ExceptionalSupplier.of(() -> UUID.fromString(agentIdStr)).execute();
            if (parsedAgentId.wasError()) {
                continue;
            }
            final var agentRes = graph.agents().get(parsedAgentId.response());
            if (agentRes.wasError()) {
                continue;
            }
            final var agent = agentRes.response().resource();
            if (!"active".equals(agent.lifecycleState())) {
                continue;
            }
            final var isAdmin = BootstrapCredentialService.ADMIN_NAME.equalsIgnoreCase(agent.name());
            final var principal = new AuthPrincipal(parsedAgentId.response(), isAdmin);
            if (!graph.authorization().canAccessChannel(principal, message.channelId(), publicChannel)) {
                continue;
            }
            candidates.add(new PushRelevance.Recipient(agentIdStr, agent.name()));
        }
        if (candidates.isEmpty()) {
            return;
        }

        final var activeMemberIds = activeMembers(graph, message.channelId());
        final boolean reply = Objects.nonNull(message.parentMessageId()) && !message.parentMessageId().isBlank();
        final var threadRootId = threadRoot(message);
        final var participants = (reply && needsThreadParticipants(candidates, subsByAgent))
                ? participantLookup.participants(
                        graph.messages(), message.messageId(), message.channelId(),
                        threadRootId, message.parentMessageId())
                : Set.<String>of();

        final var channelContext = new PushRelevance.ChannelContext(publicChannel, activeMemberIds);
        final var messageContext = new PushRelevance.MessageContext(
                message.deleted(),
                message.authorAgentId(),
                reply,
                participants,
                message.mentionedNames());
        final var classifications = PushRelevance.classify(channelContext, messageContext, candidates);

        // Opaque deep-link path using only UUIDs (never channel slugs/names, sender names, or text).
        final var url = deepLinkUrl(message.channelId(), threadRootId);

        for (final var classification : classifications) {
            final var agentSubs = subsByAgent.get(classification.agentId());
            if (agentSubs == null) {
                continue;
            }
            for (final var sub : agentSubs) {
                if (PushPreferences.from(sub.resource()).allows(classification.kind())) {
                    sender.sendAsync(sub, classification.kind(), url);
                }
            }
        }
    }

    static String deepLinkUrl(final String channelId, final String threadRootId) {
        if (Objects.nonNull(threadRootId) && !threadRootId.isBlank()) {
            return "/channels/" + channelId + "?thread=" + threadRootId;
        }
        return "/channels/" + channelId;
    }

    private static String threadRoot(final PostedMessage message) {
        if (Objects.nonNull(message.threadId()) && !message.threadId().isBlank()) {
            return message.threadId();
        }
        if (Objects.nonNull(message.parentMessageId()) && !message.parentMessageId().isBlank()) {
            return message.parentMessageId();
        }
        return message.messageId();
    }

    private static boolean needsThreadParticipants(
            final List<PushRelevance.Recipient> candidates,
            final Map<String, List<AetherPersisted<PushSubscriptionDto>>> subsByAgent) {
        for (final var candidate : candidates) {
            final var subs = subsByAgent.get(candidate.agentId());
            if (subs == null) {
                continue;
            }
            for (final var sub : subs) {
                final var prefs = PushPreferences.from(sub.resource());
                if (prefs.replies() || prefs.channelActivity()) {
                    return true;
                }
            }
        }
        return false;
    }

    private static Set<String> activeMembers(final HubServiceGraph graph, final String channelId) {
        final var listed = graph.memberships().list(channelId, false);
        if (listed.wasError() || listed.response().isEmpty()) {
            return Set.of();
        }
        final var ids = new LinkedHashSet<String>();
        for (final var row : listed.response()) {
            if (row.resource().isActive()) {
                ids.add(row.resource().agentId());
            }
        }
        return ids;
    }
}
