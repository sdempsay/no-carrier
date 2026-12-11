package org.dempsay.agenthub.app.config;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

import org.dempsay.agenthub.app.HubRuntime;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Resolution and validation of the seeded administrator key from
 * {@code AGENT_HUB_ADMIN_KEY} and {@code AGENT_HUB_ADMIN_KEY_FILE}.
 *
 * @author Shawn Dempsay {@literal <shawn@dempsay.org>}
 * @since 1.1.0
 */
class AppConfigAdminKeyTest {
    private static final String SEED = "ah_operator-chosen-key-123";

    @Test
    void resolvesTrimmedInlineValue() {
        assertEquals(SEED, AppConfig.resolveAdminKeySeed("  " + SEED + "\n", null));
    }

    @Test
    void inlineValueWinsWhenBothAreSet(@TempDir final Path dir) throws IOException {
        final Path file = dir.resolve("secret.txt");
        Files.writeString(file, "another-key-from-the-file-4567890");
        assertEquals(SEED, AppConfig.resolveAdminKeySeed(SEED, file.toString()));
    }

    @Test
    void readsFileVariantAndTrimsTrailingNewline(@TempDir final Path dir) throws IOException {
        final Path file = dir.resolve("secret.txt");
        Files.writeString(file, SEED + "\n");
        assertEquals(SEED, AppConfig.resolveAdminKeySeed(null, file.toString()));
    }

    @Test
    void blankOrUnsetMeansNoSeed() {
        assertNull(AppConfig.resolveAdminKeySeed(null, null));
        assertNull(AppConfig.resolveAdminKeySeed("", "   "));
        assertNull(AppConfig.resolveAdminKeySeed("  ", null));
    }

    @Test
    void tooShortKeyFailsWithAMessageThatCarriesNoKey() {
        final var failure = assertThrows(IllegalArgumentException.class,
                () -> AppConfig.resolveAdminKeySeed("tooshort", null));
        assertTrue(failure.getMessage().contains(AppConfig.ADMIN_KEY_ENV));
        assertFalse(failure.getMessage().contains("tooshort"), "the invalid key must not be echoed");
    }

    @Test
    void unprintableKeyFailsWithAMessageThatCarriesNoKey() {
        final var invalid = SEED + "\t" + "x";
        final var failure = assertThrows(IllegalArgumentException.class,
                () -> AppConfig.resolveAdminKeySeed(invalid, null));
        assertFalse(failure.getMessage().contains(invalid), "the invalid key must not be echoed");
    }

    @Test
    void unreadableFileFailsFast(@TempDir final Path dir) {
        final Path missing = dir.resolve("no-such-secret.txt");
        final var failure = assertThrows(IllegalArgumentException.class,
                () -> AppConfig.resolveAdminKeySeed(null, missing.toString()));
        assertTrue(failure.getMessage().contains(AppConfig.ADMIN_KEY_FILE_ENV));
    }

    @Test
    void constructorRejectsAnInvalidSeedWithoutEchoingIt() {
        final var failure = assertThrows(IllegalArgumentException.class,
                () -> AppConfig.inMemoryForTests(0).withAdminKeySeed("short"));
        assertTrue(failure.getMessage().contains("adminKeySeed"));
        assertFalse(failure.getMessage().contains("short"), "the invalid key must not be echoed");
    }

    @Test
    void fileVariantSeedsAFreshStore(@TempDir final Path dir) throws IOException {
        final Path file = dir.resolve("secret.txt");
        Files.writeString(file, SEED + "\n");
        final String seed = AppConfig.resolveAdminKeySeed(null, file.toString());
        try (final var runtime = HubRuntime.start(AppConfig.inMemoryForTests(0).withAdminKeySeed(seed))) {
            assertEquals(SEED, runtime.bootstrapAdminKey(), "the file's key seeds the fresh store");
        }
    }

    @Test
    void toStringRedactsTheSeededKey() {
        final var config = AppConfig.inMemoryForTests(0).withAdminKeySeed(SEED);
        assertFalse(config.toString().contains(SEED), "a configuration dump must not carry the key");
        assertTrue(config.toString().contains("adminKeySeed=[set]"));
        assertFalse(AppConfig.inMemoryForTests(0).toString().contains("adminKeySeed=[set]"));
    }
}
