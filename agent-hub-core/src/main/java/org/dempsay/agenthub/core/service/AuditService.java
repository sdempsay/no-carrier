package org.dempsay.agenthub.core.service;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;

import org.dempsay.aether.api.access.AetherPrincipal;
import org.dempsay.aether.api.store.AetherPersisted;
import org.dempsay.agenthub.api.model.AuditEntryDto;
import org.dempsay.agenthub.api.model.AuditEntryDtoStore;
import org.dempsay.agenthub.core.port.AuditLogEntry;
import org.dempsay.agenthub.core.port.AuditPage;
import org.dempsay.agenthub.core.port.AuditPort;
import org.dempsay.agenthub.core.port.AuthPrincipal;
import org.dempsay.utils.exceptional.api.ExceptionalResponse;
import org.dempsay.utils.exceptional.api.ExceptionalSupplier;

/**
 * Aether-backed append-only audit log. This class exposes create and list only.
 *
 * @author Shawn Dempsay {@literal <shawn@dempsay.org>}
 * @since 1.0.0
 */
public final class AuditService implements AuditPort {
    private static final int DEFAULT_LIMIT = 50;
    private static final int MAX_LIMIT = 100;
    private static final Comparator<AetherPersisted<AuditEntryDto>> NEWEST_FIRST = Comparator
            .comparing((AetherPersisted<AuditEntryDto> row) -> row.metadata().createdAt())
            .thenComparing((final var row) -> row.metadata().id())
            .reversed();

    private final AuditEntryDtoStore store;

    /**
     * Creates the audit service.
     *
     * @param store audit row store
     */
    public AuditService(final AuditEntryDtoStore store) {
        this.store = store;
    }

    @Override
    public ExceptionalResponse<Boolean> record(final AuthPrincipal actor, final String action,
            final String targetType, final String targetId) {
        if (Objects.isNull(actor) || isBlank(action) || isBlank(targetType) || isBlank(targetId)) {
            return ExceptionalResponse.failure();
        }
        final var created = store.create((final var e) -> { }, AetherPrincipal.system(), new AuditEntryDto(
                actor.agentId().toString(), actor.credentialId(), action, targetType, targetId));
        return created.wasError() ? ExceptionalResponse.failure() : ExceptionalResponse.success(Boolean.TRUE);
    }

    @Override
    public ExceptionalResponse<AuditPage> list(final String before, final int limit) {
        final var decoded = ExceptionalSupplier.of(() -> MessageCursor.decodeOptional(before)).execute();
        if (decoded.wasError()) {
            return ExceptionalResponse.failure();
        }
        final var listed = store.list((final var e) -> { }, AetherPrincipal.system());
        if (listed.wasError()) {
            return ExceptionalResponse.failure();
        }
        final var rows = new ArrayList<>(listed.response());
        rows.sort(NEWEST_FIRST);
        if (decoded.response().isPresent()) {
            final var cursor = decoded.response().get();
            rows.removeIf((final var row) -> !MessageCursor.of(row.metadata().createdAt(), row.metadata().id())
                    .isOlderThan(cursor));
        }
        final int effective = Math.min(limit > 0 ? limit : DEFAULT_LIMIT, MAX_LIMIT);
        final boolean more = rows.size() > effective;
        final List<AetherPersisted<AuditEntryDto>> page = more ? rows.subList(0, effective) : rows;
        final var entries = page.stream().map(AuditService::toEntry).toList();
        final String next = more
                ? MessageCursor.of(page.get(page.size() - 1).metadata().createdAt(),
                        page.get(page.size() - 1).metadata().id()).encode()
                : null;
        return ExceptionalResponse.success(new AuditPage(entries, next));
    }

    private static boolean isBlank(final String value) {
        return Objects.isNull(value) || value.isBlank();
    }

    private static AuditLogEntry toEntry(final AetherPersisted<AuditEntryDto> row) {
        final var body = row.resource();
        return new AuditLogEntry(row.metadata().id(), body.actorAgentId(), body.credentialId(), body.action(),
                body.targetType(), body.targetId(), row.metadata().createdAt().toString());
    }
}
