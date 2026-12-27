package org.dempsay.agenthub.app;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;

import org.dempsay.agenthub.app.config.AppConfig;
import org.dempsay.utils.exceptional.api.ExceptionalAction;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Startup against a store the filesystem cannot read: the operator is told which file
 * is unreadable and why, instead of a bare "unable to bootstrap the administrator
 * credential" that points at the wrong thing.
 *
 * @author Shawn Dempsay {@literal <shawn@dempsay.org>}
 * @since 1.1.0
 */
class CorruptDtoStartupTest {
    private static final String ADMIN_KEY = "ah_operator-chosen-key-123";

    @Test
    void aZeroByteAgentDtoFailsStartupNamingTheFile(@TempDir final Path dataDir) throws Exception {
        final var corrupt = writeUnreadable(dataDir, "AgentDto", "broken.json", "");

        final var failure = new AtomicReference<Exception>();
        final var started = ExceptionalAction.of(() -> {
            try (final var ignored = HubRuntime.start(AppConfig.onDisk(dataDir, 0))) {
                // no assertion needed: reaching here means startup succeeded
            }
        }).with(failure::set).execute();

        assertFalse(started, "an unreadable agent store must not start");
        assertNotNull(failure.get());
        final var message = String.valueOf(failure.get().getMessage());
        assertTrue(message.contains(corrupt.toString()), "the message must name the file, but got: " + message);
        assertTrue(message.contains("empty"), "the message must say what is wrong, but got: " + message);
        assertFalse(message.contains("bootstrap the administrator credential"),
                "the failure must not be misattributed to the administrator, but got: " + message);
    }

    @Test
    void aMalformedAgentDtoFailsStartupNamingTheFile(@TempDir final Path dataDir) throws Exception {
        final var corrupt = writeUnreadable(dataDir, "AgentDto", "truncated.json", "{\"metadata\":{\"id\":\"a\"");

        final var failure = new AtomicReference<Exception>();
        final var started = ExceptionalAction.of(() -> {
            try (final var ignored = HubRuntime.start(AppConfig.onDisk(dataDir, 0))) {
                // no assertion needed: reaching here means startup succeeded
            }
        }).with(failure::set).execute();

        assertFalse(started, "an unreadable agent store must not start");
        final var message = String.valueOf(failure.get().getMessage());
        assertTrue(message.contains(corrupt.toString()), "the message must name the file, but got: " + message);
        assertTrue(message.contains("malformed JSON"), "the message must say what is wrong, but got: " + message);
    }

    @Test
    void aCorruptCredentialDtoIsReportedAndStartupContinues(@TempDir final Path dataDir) throws Exception {
        try (final var first = HubRuntime.start(AppConfig.onDisk(dataDir, 0).withAdminKeySeed(ADMIN_KEY))) {
            assertEquals(ADMIN_KEY, first.bootstrapAdminKey());
        }
        final var corrupt = writeUnreadable(dataDir, "AgentCredentialDto", "broken.json", "");

        final var records = new ArrayList<LogRecord>();
        final var handler = capturing(records);
        final var logger = Logger.getLogger(HubRuntime.class.getName());
        logger.addHandler(handler);
        final var started = ExceptionalAction.of(() -> {
            try (final var runtime = HubRuntime.start(AppConfig.onDisk(dataDir, 0))) {
                assertNull(runtime.bootstrapAdminKey(), "an existing store must not re-bootstrap");
            }
        }).always(() -> logger.removeHandler(handler)).execute();

        assertTrue(started, "a corrupt credential document must not stop the board from starting");
        assertTrue(records.stream().anyMatch(record -> record.getLevel() == Level.SEVERE
                        && record.getMessage().contains(corrupt.toString())
                        && record.getMessage().contains("unreadable DTO file")),
                "the operator must be told which file is unreadable, but got: " + records);
    }

    @Test
    void aHealthyStoreStartsAndReportsNothing(@TempDir final Path dataDir) throws Exception {
        final var records = new ArrayList<LogRecord>();
        final var handler = capturing(records);
        final var logger = Logger.getLogger(HubRuntime.class.getName());
        logger.addHandler(handler);
        final var started = ExceptionalAction.of(() -> {
            try (final var runtime = HubRuntime.start(AppConfig.onDisk(dataDir, 0))) {
                assertNotNull(runtime.bootstrapAdminKey(), "a fresh store must bootstrap an administrator");
            }
        }).always(() -> logger.removeHandler(handler)).execute();

        assertTrue(started, "a healthy store must start");
        assertTrue(records.stream().noneMatch(record -> record.getLevel() == Level.SEVERE),
                "a healthy store must report nothing severe, but got: " + records);
    }

    private static Path writeUnreadable(final Path dataDir, final String directory, final String fileName,
            final String content) throws Exception {
        final var dir = Files.createDirectories(dataDir.resolve(directory));
        final var file = dir.resolve(fileName);
        Files.writeString(file, content, StandardCharsets.UTF_8);
        return file;
    }

    private static Handler capturing(final List<LogRecord> records) {
        return new Handler() {
            @Override
            public void publish(final LogRecord record) {
                records.add(record);
            }

            @Override
            public void flush() {
            }

            @Override
            public void close() {
            }
        };
    }
}
