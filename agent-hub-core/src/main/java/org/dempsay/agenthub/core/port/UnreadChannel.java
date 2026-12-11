package org.dempsay.agenthub.core.port;

import java.util.List;

import org.dempsay.aether.api.store.AetherPersisted;
import org.dempsay.agenthub.api.model.ChannelDto;
import org.dempsay.agenthub.api.model.MessageDto;

/**
 * Unread messages for one channel in an unread sweep.
 *
 * @param channel channel record and metadata
 * @param messages unread messages in the channel, newest first (oldest unread page when capped)
 * @param newestMessageId metadata id of the newest returned unread message in this channel
 * @param newestCursor opaque pagination cursor of {@code newestMessageId}
 * @param hasMore true when additional newer unread messages remain beyond the page limit
 * @param nextCursor opaque cursor to pass as {@code after} to fetch the next page of this
 *     channel, or {@code null} when the channel is exhausted
 * @param remaining exact number of unread messages beyond this page; zero when exhausted
 * @param remainingExact true when {@code remaining} was computed from the full per-channel
 *     scan; always true today, kept explicit so consumers never have to guess
 * @author Shawn Dempsay {@literal <shawn@dempsay.org>}
 * @since 1.0.0
 */
public record UnreadChannel(
        AetherPersisted<ChannelDto> channel,
        List<AetherPersisted<MessageDto>> messages,
        String newestMessageId,
        String newestCursor,
        boolean hasMore,
        String nextCursor,
        int remaining,
        boolean remainingExact) {
}
