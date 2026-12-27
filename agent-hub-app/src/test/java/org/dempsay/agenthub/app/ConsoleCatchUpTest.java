package org.dempsay.agenthub.app;

import static org.junit.jupiter.api.Assertions.assertFalse;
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

    @Test
    void threadStateEditorsResetNullsGuardEscapeAndDefaultWaitingOnIndex() {
        final String threads = consoleModule("components/threads.js");
        final String patch = functionBody(threads, "async patchThreadState(body, successMsg) {",
                "async setThreadState(state) {");
        assertTrue(patch.contains("merged.waitingOn = updated.waitingOn ?? null;"),
                "patchThreadState() must reset waitingOn when omitted by Gson");
        assertTrue(patch.contains("merged.headline = updated.headline ?? null;"),
                "patchThreadState() must reset headline when omitted by Gson");
        assertTrue(patch.contains("merged.threadState = updated.threadState ?? \"open\";"),
                "patchThreadState() must default threadState when omitted by Gson");

        final String waitingOnKeydown = functionBody(threads, "waitingOnKeydown(e) {",
                "async selectWaitingOn(name) {");
        final int escapeStart = waitingOnKeydown.indexOf("e.key === \"Escape\"");
        assertTrue(escapeStart >= 0, "waitingOnKeydown() must handle Escape");
        final String escapeBranch = waitingOnKeydown.substring(escapeStart);
        assertTrue(escapeBranch.contains("e.stopPropagation();"),
                "waitingOnKeydown() must stop Escape propagation so the thread pane stays open");

        final String startWaitingOn = functionBody(threads, "startEditWaitingOn() {", "waitingOnSuggestions() {");
        assertTrue(startWaitingOn.contains("this.waitingOnActiveIndex = -1;"),
                "startEditWaitingOn() must start with no suggestion selected (-1)");
        final String commitWaitingOn = functionBody(threads, "async commitWaitingOn() {", "async clearWaitingOn() {");
        assertTrue(commitWaitingOn.contains("this.waitingOnActiveIndex = -1;"),
                "commitWaitingOn() error reopen must reset waitingOnActiveIndex to -1");
        assertFalse(commitWaitingOn.contains("waitingOnActiveIndex = 0"),
                "commitWaitingOn() must not preselect suggestion index 0");

        assertTrue(threads.contains("threadStatusLabel(m) {"),
                "threads.js must define threadStatusLabel(m) for topic-row status labels");
        assertFalse(threads.contains("threadEditState"),
                "orphaned threadEditState writes must stay removed from threads.js");

        final String state = consoleModule("state.js");
        assertTrue(state.contains("waitingOnActiveIndex: -1,"),
                "createConsoleState() must default waitingOnActiveIndex to -1");
        assertFalse(state.contains("threadEditState"),
                "orphaned threadEditState field must stay removed from state.js");

        final String lifecycle = consoleModule("components/lifecycle.js");
        final String initBody = functionBody(lifecycle, "init() {", "resetSessionState() {");
        final int stateMenuGuard = initBody.indexOf("if (this.showThreadStateMenu) {");
        final int closeThreadFallback = initBody.indexOf("if (this.openThreadId) this.closeThread();");
        assertTrue(stateMenuGuard >= 0, "lifecycle Escape handler must close showThreadStateMenu");
        assertTrue(closeThreadFallback > stateMenuGuard,
                "showThreadStateMenu Escape guard must run before closeThread()");

        final String consoleHtml = consoleHtmlSource();
        assertTrue(consoleHtml.contains("@keydown.escape.prevent.stop=\"cancelEditHeadline()\""),
                "headline input must stop Escape propagation so the thread pane stays open");
        assertTrue(consoleHtml.contains("@input=\"waitingOnActiveIndex = -1\""),
                "waiting-on input must reset waitingOnActiveIndex to -1 on typing");
        assertFalse(consoleHtml.contains("waitingOnActiveIndex = 0"),
                "console.html must not preselect suggestion index 0");
    }

    private static Path consoleWebJsRoot() {
        for (final var root : List.of(Path.of("src/main/web/js"), Path.of("agent-hub-app/src/main/web/js"))) {
            if (Files.isDirectory(root)) {
                return root;
            }
        }
        throw new AssertionError("console web sources should exist under src/main/web/js");
    }

    private static String consoleHtmlSource() {
        for (final var path : List.of(
                Path.of("src/main/resources/web/console.html"),
                Path.of("agent-hub-app/src/main/resources/web/console.html"))) {
            if (Files.isRegularFile(path)) {
                final var read = ExceptionalSupplier.of(() -> Files.readString(path, StandardCharsets.UTF_8)).execute();
                assertTrue(read.wasNoError(), "console.html should be readable");
                return read.response();
            }
        }
        throw new AssertionError("console.html should exist under src/main/resources/web/console.html");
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
