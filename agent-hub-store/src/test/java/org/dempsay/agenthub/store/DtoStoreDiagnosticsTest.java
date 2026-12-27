package org.dempsay.agenthub.store;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import org.dempsay.agenthub.api.model.AgentDto;
import org.dempsay.agenthub.api.model.ChannelDto;
import org.dempsay.agenthub.core.HubDefaults;
import org.dempsay.agenthub.core.service.NoOpNotificationPort;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Tests for {@link DtoStoreDiagnostics}: every unreadable DTO document is reported with
 * its exact path and a reason an operator can act on.
 *
 * @author Shawn Dempsay {@literal <shawn@dempsay.org>}
 * @since 1.1.0
 */
class DtoStoreDiagnosticsTest {
    private static final List<String> RESOURCE_DIRS = List.of(
            "AgentDto", "AgentCredentialDto", "ChannelDto", "MessageDto", "ReadCursorDto",
            "ArchiveAuditDto", "AuditEntryDto", "ChannelMembershipDto", "PushSubscriptionDto");

    @Test
    void aHealthyStoreReportsNothing(@TempDir final Path root) {
        final var graph = HubServiceFactory.create(true, root, HubDefaults.DEFAULT_PBKDF2_ITERATIONS,
                new NoOpNotificationPort());
        final var admin = graph.bootstrap().initializeAdmin("admin", "correct-horse-battery-staple");
        assertTrue(admin.wasNoError());
        final var adminId = graph.agents().list().response().get(0).metadata().id();
        assertTrue(graph.agents().create(AgentDto.of("worker", "agent", "online", "active")).wasNoError());
        assertTrue(graph.channels().create(new ChannelDto("general", "General", "public", adminId, false,
                null, null, null, null, null, null, null, null, null)).wasNoError());

        final var problems = DtoStoreDiagnostics.scan(root);

        assertTrue(problems.isEmpty(), () -> "unexpected problems: " + problems);
    }

    @Test
    void aMissingStoreReportsNothing(@TempDir final Path root) {
        assertTrue(DtoStoreDiagnostics.scan(root).isEmpty());
    }

    @Test
    void reportsAZeroByteDocumentInEveryResourceDirectory(@TempDir final Path root) throws Exception {
        for (final var directory : RESOURCE_DIRS) {
            final var dir = Files.createDirectories(root.resolve(directory));
            Files.writeString(dir.resolve("broken.json"), "", StandardCharsets.UTF_8);
        }

        final var problems = DtoStoreDiagnostics.scan(root);

        assertEquals(RESOURCE_DIRS.size(), problems.size(), () -> "problems: " + problems);
        for (final var directory : RESOURCE_DIRS) {
            final var expected = root.resolve(directory).resolve("broken.json");
            final var problem = problems.stream()
                    .filter(candidate -> candidate.path().equals(expected))
                    .findFirst();
            assertTrue(problem.isPresent(), "no problem reported for " + expected);
            assertTrue(problem.get().reason().contains("empty"), problem.get().reason());
        }
    }

    @Test
    void reportsAZeroByteSingletonDocument(@TempDir final Path root) throws Exception {
        final var dir = Files.createDirectories(root.resolve("HubSettingsDto"));
        final var file = dir.resolve("_singleton.json");
        Files.writeString(file, "", StandardCharsets.UTF_8);

        final var problems = DtoStoreDiagnostics.scan(root);

        assertEquals(1, problems.size(), () -> "problems: " + problems);
        assertEquals(file, problems.get(0).path());
        assertTrue(problems.get(0).reason().contains("empty"), problems.get(0).reason());
    }

    @Test
    void reportsMalformedJson(@TempDir final Path root) throws Exception {
        final var dir = Files.createDirectories(root.resolve("AgentDto"));
        final var file = dir.resolve("truncated.json");
        Files.writeString(file, "{\"metadata\":{\"id\":\"a\"", StandardCharsets.UTF_8);

        final var problems = DtoStoreDiagnostics.scan(root);

        assertEquals(1, problems.size(), () -> "problems: " + problems);
        assertEquals(file, problems.get(0).path());
        assertTrue(problems.get(0).reason().contains("malformed JSON"), problems.get(0).reason());
    }

    @Test
    void reportsAnEnvelopeThatIsNotAnObject(@TempDir final Path root) throws Exception {
        final var dir = Files.createDirectories(root.resolve("ChannelDto"));
        final var file = dir.resolve("array.json");
        Files.writeString(file, "[]", StandardCharsets.UTF_8);

        final var problems = DtoStoreDiagnostics.scan(root);

        assertEquals(1, problems.size(), () -> "problems: " + problems);
        assertTrue(problems.get(0).reason().contains("object envelope"), problems.get(0).reason());
    }

    @Test
    void reportsMetadataWithoutAnId(@TempDir final Path root) throws Exception {
        final var dir = Files.createDirectories(root.resolve("MessageDto"));
        final var file = dir.resolve("noid.json");
        Files.writeString(file, "{\"metadata\":{\"version\":\"1\"},\"resource\":{}}", StandardCharsets.UTF_8);

        final var problems = DtoStoreDiagnostics.scan(root);

        assertEquals(1, problems.size(), () -> "problems: " + problems);
        assertTrue(problems.get(0).reason().contains("no id"), problems.get(0).reason());
    }

    @Test
    void reportsAMissingResource(@TempDir final Path root) throws Exception {
        final var dir = Files.createDirectories(root.resolve("ReadCursorDto"));
        final var file = dir.resolve("noresource.json");
        Files.writeString(file, "{\"metadata\":{\"id\":\"abc\"}}", StandardCharsets.UTF_8);

        final var problems = DtoStoreDiagnostics.scan(root);

        assertEquals(1, problems.size(), () -> "problems: " + problems);
        assertTrue(problems.get(0).reason().contains("missing resource"), problems.get(0).reason());
    }

    @Test
    void reportsAResourceOfTheWrongShape(@TempDir final Path root) throws Exception {
        final var dir = Files.createDirectories(root.resolve("AgentDto"));
        final var file = dir.resolve("wrongshape.json");
        Files.writeString(file, "{\"metadata\":{\"id\":\"abc\"},\"resource\":\"not-an-object\"}",
                StandardCharsets.UTF_8);

        final var problems = DtoStoreDiagnostics.scan(root);

        assertEquals(1, problems.size(), () -> "problems: " + problems);
        assertTrue(problems.get(0).reason().contains("AgentDto"), problems.get(0).reason());
    }

    @Test
    void reportsOnlyTheUnreadableDocumentBesideAValidOne(@TempDir final Path root) throws Exception {
        final var graph = HubServiceFactory.create(true, root, HubDefaults.DEFAULT_PBKDF2_ITERATIONS,
                new NoOpNotificationPort());
        assertTrue(graph.bootstrap().initializeAdmin("admin", "correct-horse-battery-staple").wasNoError());
        final var dir = root.resolve("AgentDto");
        final var corrupt = dir.resolve("broken.json");
        Files.writeString(corrupt, "", StandardCharsets.UTF_8);

        final var problems = DtoStoreDiagnostics.scan(root);

        assertEquals(1, problems.size(), () -> "problems: " + problems);
        assertEquals(corrupt, problems.get(0).path());
        assertFalse(problems.get(0).reason().isBlank());
    }

    @Test
    void ignoresFilesThatAreNotDtoDocuments(@TempDir final Path root) throws Exception {
        final var dir = Files.createDirectories(root.resolve("MessageDto"));
        Files.writeString(dir.resolve("notes.txt"), "not a document", StandardCharsets.UTF_8);

        assertTrue(DtoStoreDiagnostics.scan(root).isEmpty());
    }

    @Test
    void problemTextNamesThePathAndTheReason(@TempDir final Path root) throws Exception {
        final var dir = Files.createDirectories(root.resolve("AgentDto"));
        final var file = dir.resolve("broken.json");
        Files.writeString(file, "", StandardCharsets.UTF_8);

        final var problem = DtoStoreDiagnostics.scan(root).get(0);

        assertEquals(file + ": " + problem.reason(), problem.toString());
    }
}
