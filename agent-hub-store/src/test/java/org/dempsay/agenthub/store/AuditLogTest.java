package org.dempsay.agenthub.store;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

import org.dempsay.agenthub.api.model.AuditEntryDto;
import org.dempsay.agenthub.core.port.AuditLogEntry;
import org.dempsay.agenthub.core.port.AuditPort;
import org.dempsay.agenthub.core.port.AuthPrincipal;
import org.dempsay.agenthub.core.service.AuditService;
import org.dempsay.agenthub.store.memory.MemoryAuditEntryDtoStore;
import org.junit.jupiter.api.Test;

/**
 * The audit log is append-only, newest first, paged, and holds identifiers only.
 *
 * @author Shawn Dempsay {@literal <shawn@dempsay.org>}
 */
class AuditLogTest {
    private final AuditService audit = new AuditService(new MemoryAuditEntryDtoStore());
    private final AuthPrincipal actor = new AuthPrincipal(UUID.randomUUID(), true, UUID.randomUUID().toString());

    @Test
    void recordsActorCredentialActionAndTargetWithATimestamp() {
        final var target = UUID.randomUUID().toString();
        assertTrue(audit.record(actor, AuditPort.CHANNEL_CREATE, "channel", target).wasNoError());
        assertTrue(audit.record(new AuthPrincipal(actor.agentId(), true), AuditPort.AGENT_WAKE_CLEAR, "agent", target)
                .wasNoError());

        final var page = audit.list(null, 50).response();
        assertEquals(2, page.entries().size());
        assertNull(page.nextBefore());
        final var newest = page.entries().get(0);
        assertEquals(AuditPort.AGENT_WAKE_CLEAR, newest.action());
        assertNull(newest.credentialId(), "a principal without a known credential records none");
        final var oldest = page.entries().get(1);
        assertEquals(actor.agentId().toString(), oldest.actorAgentId());
        assertEquals(actor.credentialId(), oldest.credentialId());
        assertEquals("channel", oldest.targetType());
        assertEquals(target, oldest.targetId());
        assertTrue(oldest.at().endsWith("Z"), oldest.at());
    }

    @Test
    void pagesNewestFirstWithoutGapsOrRepeats() {
        final var expected = new ArrayList<String>();
        for (int i = 0; i < 7; i++) {
            final var target = UUID.randomUUID().toString();
            expected.add(0, target);
            assertTrue(audit.record(actor, AuditPort.CHANNEL_UPDATE, "channel", target).wasNoError());
        }

        final var seen = new ArrayList<String>();
        String before = null;
        int pages = 0;
        do {
            final var page = audit.list(before, 3).response();
            page.entries().stream().map(AuditLogEntry::targetId).forEach(seen::add);
            before = page.nextBefore();
            pages++;
        } while (before != null);

        assertEquals(expected, seen);
        assertEquals(3, pages);
        assertEquals(7, audit.list(null, 500).response().entries().size());
        assertEquals(7, audit.list(null, 0).response().entries().size(), "non-positive limit uses the default");
        assertTrue(audit.list("not-a-cursor", 3).wasError());
    }

    @Test
    void rejectsIncompleteRows() {
        assertTrue(audit.record(null, AuditPort.CHANNEL_CREATE, "channel", "x").wasError());
        assertTrue(audit.record(actor, null, "channel", "x").wasError());
        assertTrue(audit.record(actor, AuditPort.CHANNEL_CREATE, "channel", " ").wasError());
        assertTrue(audit.list(null, 10).response().entries().isEmpty());
    }

    @Test
    void thePortAndTheRowOnlyAppendAndOnlyHoldIdentifiers() {
        final var portMethods = Arrays.stream(AuditPort.class.getDeclaredMethods())
                .filter((final var method) -> !Modifier.isStatic(method.getModifiers()))
                .map((final var method) -> method.getName())
                .collect(Collectors.toSet());
        assertEquals(Set.of("record", "list"), portMethods, "no update or delete is exposed");

        final var rowFields = Arrays.stream(AuditEntryDto.class.getRecordComponents())
                .map((final var component) -> component.getName())
                .toList();
        assertEquals(List.of("actorAgentId", "credentialId", "action", "targetType", "targetId"), rowFields,
                "no body, prompt, token, or key field exists");
    }
}
