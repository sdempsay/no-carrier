package org.dempsay.agenthub.core.port;

import java.util.List;

import org.dempsay.aether.api.store.AetherPersisted;
import org.dempsay.agenthub.api.model.MessageDto;

/**
 * One bounded page of message search results, ordered newest first by {@code (createdAt, id)}.
 *
 * @param messages messages on this page, newest first
 * @param remaining exact count of matching messages strictly older than this page ({@code 0} on
 *     empty or final pages)
 * @param nextCursor opaque cursor of the last returned message to pass as {@code cursor} for the
 *     next older page, or {@code null} when {@code remaining == 0}
 * @author Shawn Dempsay {@literal <shawn@dempsay.org>}
 * @since 1.1.0
 */
public record MessageSearchPage(
        List<AetherPersisted<MessageDto>> messages,
        int remaining,
        String nextCursor) {
}
