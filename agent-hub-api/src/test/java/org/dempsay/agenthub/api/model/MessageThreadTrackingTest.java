package org.dempsay.agenthub.api.model;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.concurrent.atomic.AtomicReference;

import org.dempsay.utils.exceptional.api.ExceptionalResponse;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * Thread tracking fields on {@link MessageDto}: headline, state, and waiting-on identity.
 *
 * <p>Older documents omit the new components, so a missing value must read as a plain open thread
 * with no headline.
 *
 * @author Shawn Dempsay {@literal <shawn@dempsay.org>}
 */
class MessageThreadTrackingTest {
    private AtomicReference<Exception> error;

    @BeforeEach
    void setUp() {
        error = new AtomicReference<>();
    }

    @Test
    void rootsWithoutTheNewFieldsReadAsOpenWithNoHeadline() {
        final var root = MessageDto.post("channel-1", "agent-1", "old client post", "plain");
        assertTrue(root.isThreadRoot());
        assertEquals("open", root.effectiveThreadState());
        assertNull(root.headline());
        assertNull(root.waitingOn());

        final var reply = MessageDto.reply("channel-1", "root-1", "root-1", "agent-1", "answer", "plain");
        assertFalse(reply.isThreadRoot());
        assertEquals("open", reply.effectiveThreadState());
    }

    @Test
    void postCarriesThreadFieldsAndCopiesKeepThem() {
        final var root = MessageDto.post("channel-1", "agent-1", "body", "plain", "Ship it?", "waiting", "shawn");
        assertEquals("Ship it?", root.headline());
        assertEquals("waiting", root.effectiveThreadState());
        assertEquals("shawn", root.waitingOn());

        assertEquals("waiting", root.withPinned(true).effectiveThreadState());
        assertEquals("Ship it?", root.withArchived(true).headline());
        assertEquals("shawn", root.tombstone("2026-01-01T00:00:00Z", "agent-1").waitingOn());
    }

    @Test
    void withThreadStateAndWithHeadlineClearOnBlankAndKeepOnNull() {
        final var root = MessageDto.post("channel-1", "agent-1", "body", "plain", "Ship it?", "waiting", "shawn");

        final var cleared = root.withThreadState("", "  ").withHeadline(" ");
        assertEquals("open", cleared.effectiveThreadState());
        assertNull(cleared.waitingOn());
        assertNull(cleared.headline());

        final var kept = root.withThreadState(null, null).withHeadline(null);
        assertEquals("waiting", kept.effectiveThreadState());
        assertEquals("shawn", kept.waitingOn());
        assertEquals("Ship it?", kept.headline());

        assertEquals("done", root.withThreadState("done", null).effectiveThreadState());
    }

    @Test
    void builderAcceptsThreadFieldsAndRejectsAnUnknownState() {
        final ExceptionalResponse<MessageDto> response = new MessageDtoBuilder()
                .channelId("channel-1")
                .authorAgentId("agent-1")
                .body("hello")
                .format("plain")
                .deleted(false)
                .headline("Ship it?")
                .threadState("waiting")
                .waitingOn("shawn")
                .build(error::set);
        assertTrue(response.wasNoError());
        assertEquals("waiting", response.response().effectiveThreadState());

        final ExceptionalResponse<MessageDto> bad = new MessageDtoBuilder()
                .channelId("channel-1")
                .authorAgentId("agent-1")
                .body("hello")
                .format("plain")
                .deleted(false)
                .threadState("stale")
                .build(error::set);
        assertTrue(bad.wasError());
    }

    @Test
    void builderAcceptsRootsWithoutThreadFields() {
        final ExceptionalResponse<MessageDto> response = new MessageDtoBuilder()
                .channelId("channel-1")
                .authorAgentId("agent-1")
                .body("hello board")
                .format("plain")
                .deleted(false)
                .build(error::set);
        assertTrue(response.wasNoError());
        assertEquals("open", response.response().effectiveThreadState());
    }
}
