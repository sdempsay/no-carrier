package org.dempsay.agenthub.core.service;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

import org.dempsay.agenthub.core.port.PushKind;
import org.dempsay.utils.exceptional.api.ExceptionalSupplier;

/**
 * Classifies one stored message into at most one {@link PushKind} per eligible recipient.
 *
 * <p>Precedence is strictly {@code mention > directMessage > reply > channelActivity}.
 * The message author is never included, and tombstones select nobody. Callers must pass only
 * recipients that are active and authorized to read the message's channel.
 *
 * <p>Direct-message detection uses the hub's channel model: a private channel is treated as a
 * DM only when it has exactly two active members, the author is one of those two members, and
 * the recipient is the other. Channel-activity notifications require the recipient to be an
 * active member of the channel, so enabling Channel activity only covers joined channels rather
 * than every public channel on the board.
 *
 * @since 1.1.0
 */
public final class PushRelevance {
    private PushRelevance() {
    }

    /**
     * One authorized active candidate recipient.
     *
     * @param agentId agent id
     * @param name agent handle, matched case-insensitively against extracted {@code @mentions}
     */
    public record Recipient(String agentId, String name) {
    }

    /**
     * Single winning classification for one recipient on one message.
     *
     * @param agentId recipient agent id
     * @param kind highest-precedence push kind
     */
    public record Classification(String agentId, PushKind kind) {
    }

    /**
     * Channel attributes relevant to push classification.
     *
     * @param publicChannel whether the channel visibility is {@code public}
     * @param activeMemberIds active member ids on the channel
     */
    public record ChannelContext(boolean publicChannel, Set<String> activeMemberIds) {
    }

    /**
     * Message attributes relevant to push classification.
     *
     * @param deleted whether the message is a tombstone
     * @param authorAgentId author id (excluded)
     * @param reply whether the message is a reply in a thread
     * @param threadParticipantAgentIds authors of the thread root, parent message, and replies
     * @param mentionedNames lowercase {@code @name} handles extracted by {@code WakeRules.extractMentions}
     */
    public record MessageContext(
            boolean deleted,
            String authorAgentId,
            boolean reply,
            Set<String> threadParticipantAgentIds,
            Set<String> mentionedNames) {
    }

    /**
     * Classifies each eligible recipient for one message.
     *
     * @param channel channel context
     * @param message message context
     * @param recipients active, read-authorized candidate recipients
     * @return at most one classification per recipient agent
     */
    public static List<Classification> classify(
            final ChannelContext channel,
            final MessageContext message,
            final List<Recipient> recipients) {
        if (Objects.isNull(channel) || Objects.isNull(message) || message.deleted()
                || Objects.isNull(recipients) || recipients.isEmpty()) {
            return List.of();
        }
        final var results = new LinkedHashMap<String, PushKind>();
        for (final var recipient : recipients) {
            if (Objects.isNull(recipient) || Objects.isNull(recipient.agentId())) {
                continue;
            }
            if (sameAgent(recipient.agentId(), message.authorAgentId())) {
                continue;
            }
            if (results.containsKey(recipient.agentId())) {
                continue;
            }
            final var kind = classifyOne(recipient, channel, message);
            if (kind != null) {
                results.put(recipient.agentId(), kind);
            }
        }
        return results.entrySet().stream()
                .map(entry -> new Classification(entry.getKey(), entry.getValue()))
                .toList();
    }

    private static PushKind classifyOne(
            final Recipient recipient,
            final ChannelContext channel,
            final MessageContext message) {
        if (isMentioned(recipient.name(), message.mentionedNames())) {
            return PushKind.MENTION;
        }
        if (isDirectMessage(channel, message.authorAgentId(), recipient.agentId())) {
            return PushKind.DIRECT_MESSAGE;
        }
        if (message.reply() && containsAgent(message.threadParticipantAgentIds(), recipient.agentId())) {
            return PushKind.REPLY;
        }
        if (containsAgent(channel.activeMemberIds(), recipient.agentId())) {
            return PushKind.CHANNEL_ACTIVITY;
        }
        return null;
    }

    private static boolean isMentioned(final String agentName, final Set<String> mentionedNames) {
        return Objects.nonNull(mentionedNames)
                && !mentionedNames.isEmpty()
                && Objects.nonNull(agentName)
                && !agentName.isBlank()
                && mentionedNames.contains(agentName.trim().toLowerCase(Locale.ROOT));
    }

    private static boolean isDirectMessage(
            final ChannelContext channel,
            final String authorAgentId,
            final String recipientAgentId) {
        if (channel.publicChannel() || sameAgent(authorAgentId, recipientAgentId)) {
            return false;
        }
        final var members = channel.activeMemberIds() == null ? Set.<String>of() : channel.activeMemberIds();
        return members.size() == 2
                && containsAgent(members, authorAgentId)
                && containsAgent(members, recipientAgentId);
    }

    private static boolean containsAgent(final Set<String> ids, final String agentId) {
        if (Objects.isNull(ids) || ids.isEmpty()) {
            return false;
        }
        for (final var id : ids) {
            if (sameAgent(id, agentId)) {
                return true;
            }
        }
        return false;
    }

    private static boolean sameAgent(final String left, final String right) {
        if (Objects.isNull(left) || Objects.isNull(right)) {
            return false;
        }
        if (left.equals(right)) {
            return true;
        }
        final var parsed = ExceptionalSupplier.of(() ->
                Boolean.valueOf(UUID.fromString(left).equals(UUID.fromString(right)))).execute();
        return parsed.wasNoError() && Boolean.TRUE.equals(parsed.response());
    }
}
