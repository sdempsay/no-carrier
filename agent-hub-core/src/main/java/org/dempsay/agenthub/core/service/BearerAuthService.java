package org.dempsay.agenthub.core.service;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.HexFormat;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;

import org.dempsay.aether.api.access.AetherPrincipal;
import org.dempsay.aether.api.store.AetherPersisted;
import org.dempsay.aether.api.store.UpdateOptions;
import org.dempsay.agenthub.api.model.AgentCredentialDto;
import org.dempsay.agenthub.api.model.AgentCredentialDtoStore;
import org.dempsay.agenthub.api.model.AgentDto;
import org.dempsay.agenthub.api.model.AgentDtoStore;
import org.dempsay.agenthub.core.port.AuthPrincipal;
import org.dempsay.agenthub.core.port.BearerAuthPort;
import org.dempsay.agenthub.core.port.CredentialHashPort;
import org.dempsay.utils.exceptional.api.ExceptionalResponse;
import org.dempsay.utils.exceptional.api.ExceptionalSupplier;

/**
 * Default bearer token authentication service.
 *
 * @author Shawn Dempsay {@literal <shawn@dempsay.org>}
 * @since 1.0.0
 */
public class BearerAuthService implements BearerAuthPort {
    /** Least time between two stored {@code lastSeen} writes for one agent. */
    static final Duration LAST_SEEN_INTERVAL = Duration.ofMinutes(1);

    private final AgentCredentialDtoStore credentialStore;

    private final AgentDtoStore agentStore;

    private final CredentialHashPort hashPort;

    private final Clock clock;

    private final ConcurrentHashMap<String, CachedAuth> cache = new ConcurrentHashMap<>();

    private final ConcurrentHashMap<String, Instant> lastSeenWrites = new ConcurrentHashMap<>();

    public BearerAuthService(
            final AgentCredentialDtoStore credentialStore,
            final AgentDtoStore agentStore,
            final CredentialHashPort hashPort) {
        this(credentialStore, agentStore, hashPort, Clock.systemUTC());
    }

    /**
     * Creates the service with a clock, which decides when {@code lastSeen} may be written again.
     *
     * @param credentialStore credential store
     * @param agentStore agent store
     * @param hashPort credential hashing
     * @param clock time source for {@code lastSeen}
     * @since 1.0.0
     */
    public BearerAuthService(
            final AgentCredentialDtoStore credentialStore,
            final AgentDtoStore agentStore,
            final CredentialHashPort hashPort,
            final Clock clock) {
        this.credentialStore = credentialStore;
        this.agentStore = agentStore;
        this.hashPort = hashPort;
        this.clock = clock;
    }

    @Override
    public ExceptionalResponse<AuthPrincipal> authenticate(final String apiKey) {
        if (apiKey == null || apiKey.isBlank()) {
            return ExceptionalResponse.failure();
        }

        final var fingerprint = fingerprint(apiKey);
        if (fingerprint != null) {
            final var cached = cache.get(fingerprint);
            if (cached != null) {
                final var fromCache = principalIfStillValid(cached);
                if (fromCache != null) {
                    return ExceptionalResponse.success(fromCache);
                }
                cache.remove(fingerprint, cached);
            }
        }

        final var credResponse = credentialStore.list(e -> { }, AetherPrincipal.system());
        if (!credResponse.wasNoError()) {
            return ExceptionalResponse.failure();
        }

        AetherPersisted<AgentCredentialDto> matched = null;
        for (final var persisted : credResponse.response()) {
            final var candidate = persisted.resource();
            if (!"active".equals(candidate.state())) {
                continue;
            }
            final var match = hashPort.matches(apiKey, candidate.keyHash());
            if (match.wasNoError() && Boolean.TRUE.equals(match.response())) {
                matched = persisted;
                break;
            }
        }
        if (matched == null) {
            return ExceptionalResponse.failure();
        }

        var cred = matched.resource();
        final var principal = principalFor(matched.metadata().id(), cred);
        if (principal == null) {
            return ExceptionalResponse.failure();
        }

        if (hashPort.needsRehash(cred.keyHash())) {
            final var refreshed = rehash(matched, apiKey);
            if (refreshed != null) {
                matched = refreshed;
                cred = matched.resource();
            }
        }

        if (fingerprint != null) {
            cache.put(fingerprint, new CachedAuth(matched.metadata().id(), cred.keyHash(), principal));
        }
        return ExceptionalResponse.success(principal);
    }

    private AuthPrincipal principalIfStillValid(final CachedAuth cached) {
        final var credResponse = credentialStore.read(e -> { }, AetherPrincipal.system(), cached.credentialId());
        if (!credResponse.wasNoError()) {
            return null;
        }
        final var cred = credResponse.response().resource();
        if (!"active".equals(cred.state()) || !Objects.equals(cached.keyHash(), cred.keyHash())) {
            return null;
        }
        return principalFor(cached.credentialId(), cred);
    }

    private AuthPrincipal principalFor(final String credentialId, final AgentCredentialDto cred) {
        final var agentResponse = agentStore.read(e -> { }, AetherPrincipal.system(), cred.agentId());
        if (!agentResponse.wasNoError()) {
            return null;
        }
        final var agent = agentResponse.response().resource();
        if (!"active".equals(agent.lifecycleState())) {
            return null;
        }
        recordLastSeen(cred.agentId(), agentResponse.response());
        return new AuthPrincipal(UUID.fromString(cred.agentId()), "admin".equalsIgnoreCase(agent.name()),
                credentialId);
    }

    /**
     * Stores the time of an authenticated request on the agent, at most once per interval. The write is a
     * single attempt against the version just read, so a concurrent change to the agent skips this write
     * and the next request tries again. It never fails the request.
     */
    private void recordLastSeen(final String agentId, final AetherPersisted<AgentDto> current) {
        final var now = clock.instant();
        final var claimed = new AtomicBoolean();
        lastSeenWrites.compute(agentId, (final var id, final var previous) -> {
            if (Objects.isNull(previous) || Duration.between(previous, now).compareTo(LAST_SEEN_INTERVAL) >= 0) {
                claimed.set(true);
                return now;
            }
            return previous;
        });
        if (!claimed.get()) {
            return;
        }
        final var written = agentStore.update(e -> { }, AetherPrincipal.system(), agentId,
                current.resource().withLastSeen(now.toString()), current.metadata().version(),
                UpdateOptions.defaults());
        if (written.wasError()) {
            lastSeenWrites.remove(agentId, now);
        }
    }

    private AetherPersisted<AgentCredentialDto> rehash(final AetherPersisted<AgentCredentialDto> matched,
            final String apiKey) {
        final var hashed = hashPort.hash(apiKey);
        if (hashed.wasError()) {
            return null;
        }
        final var current = matched.resource();
        final var rewritten = new AgentCredentialDto(
                current.agentId(),
                hashed.response(),
                current.label(),
                current.lastUsedAt(),
                current.expiresAt(),
                current.revokedAt(),
                current.state(),
                current.current());
        final var updated = credentialStore.update(e -> { }, AetherPrincipal.system(), matched.metadata().id(),
                rewritten, matched.metadata().version(), UpdateOptions.defaults());
        if (updated.wasNoError()) {
            return updated.response();
        }
        return null;
    }

    private static String fingerprint(final String apiKey) {
        final var digest = ExceptionalSupplier.of(() -> {
            final var sha = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(sha.digest(apiKey.getBytes(StandardCharsets.UTF_8)));
        }).execute();
        if (digest.wasError()) {
            return null;
        }
        return digest.response();
    }

    private record CachedAuth(String credentialId, String keyHash, AuthPrincipal principal) {
    }
}
