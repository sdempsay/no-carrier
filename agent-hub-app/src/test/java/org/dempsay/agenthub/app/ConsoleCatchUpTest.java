package org.dempsay.agenthub.app;

import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import org.dempsay.utils.exceptional.api.ExceptionalSupplier;
import org.junit.jupiter.api.Test;

/**
 * Regression guard for #84: Catch-up ingests cross-channel thread roots into the shared
 * records store, so the topic list, the channel cache, and the restored cursor must
 * filter to the open channel or other channels' roots leak into the current
 * channel view until reload. The console JavaScript is asserted over the split
 * sources under {@code src/main/web/js} (the served {@code console.html} is a thin
 * shell since #79), mirroring {@code HttpApiTest}.
 */
class ConsoleCatchUpTest {

    @Test
    void openChannelFiltersExcludeOtherChannels() {
        final String channels = consoleModule("components/channels.js");
        assertTrue(functionBody(channels, "restoreChannelCursor(id) {", "ingest(batch) {")
                        .contains("!m || m.channelId !== id"),
                "restoreChannelCursor() must ignore other channels' records");
        assertTrue(functionBody(channels, "syncCache(id) {", "roots() {")
                        .contains(".filter((m) => m.channelId === id)"),
                "syncCache() must filter to the open channel");
        assertTrue(functionBody(channels, "roots() {", "replyCount(id) {")
                        .contains("!this.channelId || m.channelId === this.channelId"),
                "roots() must filter to the open channel");

        final String sse = consoleModule("sse.js");
        assertTrue(functionBody(sse, "async onSseMessage(data) {", "onSseAgent(data) {")
                        .contains("if (!msg.channelId) msg.channelId = channelId;"),
                "onSseMessage() must backfill channelId on legacy frames");

        final String threads = consoleModule("components/threads.js");
        final String deepLink = functionBody(threads, "syncThreadFromQuery() {", "highlightMessage(id) {");
        assertTrue(deepLink.contains("String(topic.channelId) !== String(this.channelId)"),
                "syncThreadFromQuery() must detect a cross-channel deep link");
        assertTrue(deepLink.contains("channelSlugOf(topic.channelId)"),
                "syncThreadFromQuery() must route a cross-channel deep link to its own channel");
    }

    private static Path consoleWebJsRoot() {
        for (final var root : List.of(Path.of("src/main/web/js"), Path.of("agent-hub-app/src/main/web/js"))) {
            if (Files.isDirectory(root)) {
                return root;
            }
        }
        throw new AssertionError("console web sources should exist under src/main/web/js");
    }

    private static String consoleModule(final String relativePath) {
        final Path source = consoleWebJsRoot().resolve(relativePath);
        final var read = ExceptionalSupplier.of(() -> Files.readString(source, StandardCharsets.UTF_8)).execute();
        assertTrue(read.wasNoError(), "console web source should be readable: " + relativePath);
        return read.response();
    }

    private static String functionBody(final String console, final String startMarker, final String nextFunctionMarker) {
        final int start = console.indexOf(startMarker);
        assertTrue(start >= 0, "missing function: " + startMarker);
        final int end = console.indexOf(nextFunctionMarker, start);
        assertTrue(end > start, "missing following function: " + nextFunctionMarker);
        return console.substring(start, end);
    }
}
