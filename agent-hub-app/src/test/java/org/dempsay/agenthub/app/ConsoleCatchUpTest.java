package org.dempsay.agenthub.app;

import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;

import org.junit.jupiter.api.Test;

/**
 * Regression guard for #84: Catch-up ingests cross-channel thread roots into the shared
 * records store, so the topic list, the channel cache, and the restored cursor must
 * filter to the open channel or other channels' roots leak into the current
 * channel view until reload.
 */
class ConsoleCatchUpTest {

    @Test
    void openChannelFiltersExcludeOtherChannels() throws IOException {
        final String console;
        try (InputStream in = getClass().getResourceAsStream("/web/console.html")) {
            assertTrue(in != null, "console.html on classpath");
            console = new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
        assertTrue(functionBody(console, "restoreChannelCursor(id) {", "ingest(batch) {")
                        .contains("!m || m.channelId !== id"),
                "restoreChannelCursor() must ignore other channels' records");
        assertTrue(functionBody(console, "syncCache(id) {", "roots() {")
                        .contains(".filter((m) => m.channelId === id)"),
                "syncCache() must filter to the open channel");
        assertTrue(functionBody(console, "roots() {", "replyCount(id) {")
                        .contains("!this.channelId || m.channelId === this.channelId"),
                "roots() must filter to the open channel");
    }

    private static String functionBody(String console, String startMarker, String nextFunctionMarker) {
        final int start = console.indexOf(startMarker);
        assertTrue(start >= 0, "missing function: " + startMarker);
        final int end = console.indexOf(nextFunctionMarker, start);
        assertTrue(end > start, "missing following function: " + nextFunctionMarker);
        return console.substring(start, end);
    }
}
