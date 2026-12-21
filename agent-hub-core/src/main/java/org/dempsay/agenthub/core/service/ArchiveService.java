package org.dempsay.agenthub.core.service;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.dempsay.aether.api.access.AetherPrincipal;
import org.dempsay.aether.api.store.AetherPersisted;
import org.dempsay.aether.api.store.UpdateOptions;
import org.dempsay.agenthub.api.model.ArchiveAuditDto;
import org.dempsay.agenthub.api.model.ArchiveAuditDtoStore;
import org.dempsay.agenthub.api.model.ChannelDto;
import org.dempsay.agenthub.api.model.MessageDto;
import org.dempsay.agenthub.core.IdList;
import org.dempsay.agenthub.core.port.AgentRegistryPort;
import org.dempsay.agenthub.core.port.ArchivePort;
import org.dempsay.agenthub.core.port.ArchiveViews.ArchiveBatch;
import org.dempsay.agenthub.core.port.ArchiveViews.AuditEntry;
import org.dempsay.agenthub.core.port.ArchiveViews.ChannelSummary;
import org.dempsay.agenthub.core.port.ArchiveViews.PinBatch;
import org.dempsay.agenthub.core.port.ArchiveViews.StaleListing;
import org.dempsay.agenthub.core.port.ArchiveViews.StaleThread;
import org.dempsay.agenthub.core.port.ArchiveViews.SummaryVersion;
import org.dempsay.agenthub.core.port.ArchiveViews.UnarchiveBatch;
import org.dempsay.agenthub.core.port.AuthPrincipal;
import org.dempsay.agenthub.core.port.AuthorizationPort;
import org.dempsay.agenthub.core.port.ChannelPort;
import org.dempsay.agenthub.core.port.MessageVisibilityIndex.Bucket;
import org.dempsay.agenthub.core.port.Outcome;
import org.dempsay.utils.exceptional.api.ExceptionalSupplier;

/**
 * Channel archiving. Writes do not notify, so they do not wake and do not bump {@code wakeSeq}.
 * Read cursors are not touched. Unarchive leaves {@code suppressUnread} set.
 *
 * @author Shawn Dempsay {@literal <shawn@dempsay.org>}
 * @since 1.0.0
 */
public final class ArchiveService implements ArchivePort {
    /** Told to a caller that replies into an archived thread. */
    public static final String ARCHIVED_REPLY = "This thread is archived. Unarchive it before replying.";

    /** Returned when the channel has no summary. */
    public static final String NO_SUMMARY = "no summary";

    private static final int MAX_LIMIT = 100;
    private static final int DEFAULT_LIMIT = 50;
    private static final int MAX_INACTIVE_DAYS = 36500;
    private static final String PUBLIC_VISIBILITY = "public";
    private static final String FORBIDDEN = "FORBIDDEN";
    private static final String NOT_FOUND = "NOT_FOUND";
    private static final String CONFLICT = "CONFLICT";
    private static final String VALIDATION = "VALIDATION";
    private static final String INTERNAL = "INTERNAL";
    private static final String ARCHIVE = "archive";
    private static final String UNARCHIVE = "unarchive";
    private static final String CAPABILITY_REQUIRED = "The archive capability is required";

    private static final Comparator<AetherPersisted<MessageDto>> OLDEST_FIRST = Comparator
            .comparing((AetherPersisted<MessageDto> message) -> message.metadata().createdAt())
            .thenComparing(message -> message.metadata().id());

    private final IndexedMessageAccess messages;
    private final ChannelPort channels;
    private final AgentRegistryPort agents;
    private final ArchiveAuditDtoStore audits;
    private final AuthorizationPort authorization;
    private final Clock clock;

    /**
     * Creates the archive service.
     *
     * @param messages indexed message access
     * @param channels channel port
     * @param agents agent registry, for the capabilities list
     * @param audits audit log store
     * @param authorization channel visibility
     * @param clock clock used to recheck inactivity
     */
    public ArchiveService(final IndexedMessageAccess messages, final ChannelPort channels,
            final AgentRegistryPort agents, final ArchiveAuditDtoStore audits, final AuthorizationPort authorization,
            final Clock clock) {
        this.messages = messages;
        this.channels = channels;
        this.agents = agents;
        this.audits = audits;
        this.authorization = authorization;
        this.clock = clock;
    }

    @Override
    public Outcome<StaleListing> staleThreads(final AuthPrincipal principal, final String channelId,
            final int inactiveDays, final int limit) {
        final var channel = readableChannel(principal, channelId);
        if (!channel.succeeded()) {
            return Outcome.fail(channel.code(), channel.message());
        }
        final var days = inactiveProblem(inactiveDays);
        if (days != null) {
            return Outcome.fail(VALIDATION, days);
        }
        final var counts = messages.counts(channelId);
        if (counts.wasError()) {
            return Outcome.fail(INTERNAL, "Failed to read channel counts");
        }
        final var live = messages.load(channelId, false);
        if (live.wasError()) {
            return Outcome.fail(INTERNAL, "Failed to read messages");
        }
        final var cutoff = clock.instant().minus(Duration.ofDays(inactiveDays));
        final var threads = new ArrayList<StaleThread>();
        for (final var members : group(live.response()).values()) {
            final var root = rootOf(members);
            if (root == null || root.resource().isPinned()) {
                continue;
            }
            final var activity = lastActivity(members);
            if (activity.isAfter(cutoff)) {
                continue;
            }
            threads.add(new StaleThread(root.metadata().id(), activity.toString(), members.size(), false));
        }
        threads.sort(Comparator.comparing((StaleThread thread) -> Instant.parse(thread.lastActivityAt()))
                .thenComparing(StaleThread::threadId)
                .reversed());
        final int capped = cap(limit);
        final var page = threads.size() > capped ? List.copyOf(threads.subList(0, capped)) : List.copyOf(threads);
        return Outcome.ok(new StaleListing(channel.value().resource().slug(), counts.response().messageCount(),
                counts.response().threadCount(), page));
    }

    @Override
    public Outcome<ArchiveBatch> archiveThreads(final AuthPrincipal principal, final String channelId,
            final List<String> threadIds, final String summaryId, final int inactiveDays) {
        final var allowed = requireArchive(principal, channelId);
        if (!allowed.succeeded()) {
            return Outcome.fail(allowed.code(), allowed.message());
        }
        final var days = inactiveProblem(inactiveDays);
        if (days != null) {
            return Outcome.fail(VALIDATION, days);
        }
        final var summaryProblem = idProblem(summaryId, "summaryId");
        if (summaryProblem != null) {
            return Outcome.fail(VALIDATION, summaryProblem);
        }
        final var requestedIds = idsOrReject(threadIds);
        if (requestedIds == null) {
            return Outcome.fail(VALIDATION, "threadIds is required");
        }
        if (!IdList.fits(requestedIds)) {
            return Outcome.fail(VALIDATION, "threadIds is too long");
        }
        return messages.exclusive(() -> archiveHoldingLock(principal, channelId, requestedIds, summaryId, inactiveDays));
    }

    private Outcome<ArchiveBatch> archiveHoldingLock(final AuthPrincipal principal, final String channelId,
            final List<String> requestedIds, final String summaryId, final int inactiveDays) {
        final var all = messages.load(channelId, true);
        if (all.wasError()) {
            return Outcome.fail(INTERNAL, "Failed to read messages");
        }
        final var cutoff = clock.instant().minus(Duration.ofDays(inactiveDays));
        final var archived = new ArrayList<String>();
        final var already = new ArrayList<String>();
        final var missing = new ArrayList<String>();
        final var active = new ArrayList<String>();
        final var pinned = new ArrayList<String>();
        final var seen = new HashSet<String>();
        for (final var requested : requestedIds) {
            final var members = thread(all.response(), requested);
            if (members == null) {
                missing.add(requested);
                continue;
            }
            final var root = rootOf(members);
            final var rootId = root.metadata().id();
            if (!seen.add(rootId)) {
                continue;
            }
            if (root.resource().isPinned()) {
                pinned.add(rootId);
                continue;
            }
            if (allArchived(members)) {
                already.add(rootId);
                continue;
            }
            if (lastActivity(members).isAfter(cutoff)) {
                active.add(rootId);
                continue;
            }
            if (!setArchived(members, true)) {
                recordAudit(channelId, principal, ARCHIVE, archived, blankToNull(summaryId));
                return Outcome.fail(INTERNAL, "Failed to archive thread " + rootId);
            }
            archived.add(rootId);
        }
        if (!archived.isEmpty() && !recordAudit(channelId, principal, ARCHIVE, archived, blankToNull(summaryId))) {
            return Outcome.fail(INTERNAL, "Failed to record archive audit");
        }
        return Outcome.ok(new ArchiveBatch(List.copyOf(archived), List.copyOf(already), List.copyOf(missing),
                List.copyOf(active), List.copyOf(pinned)));
    }

    @Override
    public Outcome<UnarchiveBatch> unarchiveThreads(final AuthPrincipal principal, final String channelId,
            final List<String> threadIds) {
        final var allowed = requireArchive(principal, channelId);
        if (!allowed.succeeded()) {
            return Outcome.fail(allowed.code(), allowed.message());
        }
        final var requestedIds = idsOrReject(threadIds);
        if (requestedIds == null) {
            return Outcome.fail(VALIDATION, "threadIds is required");
        }
        if (!IdList.fits(requestedIds)) {
            return Outcome.fail(VALIDATION, "threadIds is too long");
        }
        return messages.exclusive(() -> unarchiveHoldingLock(principal, channelId, requestedIds));
    }

    private Outcome<UnarchiveBatch> unarchiveHoldingLock(final AuthPrincipal principal, final String channelId,
            final List<String> requestedIds) {
        final var all = messages.load(channelId, true);
        if (all.wasError()) {
            return Outcome.fail(INTERNAL, "Failed to read messages");
        }
        final var restored = new ArrayList<String>();
        final var already = new ArrayList<String>();
        final var missing = new ArrayList<String>();
        final var seen = new HashSet<String>();
        for (final var requested : requestedIds) {
            final var members = thread(all.response(), requested);
            if (members == null) {
                missing.add(requested);
                continue;
            }
            final var rootId = rootOf(members).metadata().id();
            if (!seen.add(rootId)) {
                continue;
            }
            if (!anyArchived(members)) {
                already.add(rootId);
                continue;
            }
            if (!setArchived(members, false)) {
                recordAudit(channelId, principal, UNARCHIVE, restored, null);
                return Outcome.fail(INTERNAL, "Failed to unarchive thread " + rootId);
            }
            restored.add(rootId);
        }
        if (!restored.isEmpty() && !recordAudit(channelId, principal, UNARCHIVE, restored, null)) {
            return Outcome.fail(INTERNAL, "Failed to record archive audit");
        }
        return Outcome.ok(new UnarchiveBatch(List.copyOf(restored), List.copyOf(already), List.copyOf(missing)));
    }

    @Override
    public Outcome<List<AuditEntry>> audit(final AuthPrincipal principal, final String channelId, final int limit) {
        final var channel = readableChannel(principal, channelId);
        if (!channel.succeeded()) {
            return Outcome.fail(channel.code(), channel.message());
        }
        if (!principal.isAdmin()) {
            final var grant = requireGrant(principal);
            if (!grant.succeeded()) {
                return Outcome.fail(grant.code(), grant.message());
            }
        }
        final var listed = audits.list(e -> { }, AetherPrincipal.system());
        if (listed.wasError()) {
            return Outcome.fail(INTERNAL, "Failed to read the archive audit");
        }
        final var rows = new ArrayList<AetherPersisted<ArchiveAuditDto>>();
        for (final var row : listed.response()) {
            if (channelId.equals(row.resource().channelId())) {
                rows.add(row);
            }
        }
        rows.sort(Comparator.comparing((AetherPersisted<ArchiveAuditDto> row) -> row.metadata().createdAt())
                .thenComparing(row -> row.metadata().id())
                .reversed());
        final int capped = cap(limit);
        final var entries = new ArrayList<AuditEntry>();
        for (final var row : rows) {
            if (entries.size() >= capped) {
                break;
            }
            final var body = row.resource();
            entries.add(new AuditEntry(body.agentId(), body.action(), IdList.split(body.threadIds()),
                    body.summaryId(), row.metadata().createdAt().toString()));
        }
        return Outcome.ok(List.copyOf(entries));
    }

    @Override
    public Outcome<ChannelSummary> setSummary(final AuthPrincipal principal, final String channelId,
            final String markdown, final List<String> threadIds, final String supersedes, final int maxMarkdown) {
        final var allowed = requireArchive(principal, channelId);
        if (!allowed.succeeded()) {
            return Outcome.fail(allowed.code(), allowed.message());
        }
        if (markdown == null || markdown.isBlank()) {
            return Outcome.fail(VALIDATION, "markdown is required");
        }
        if (markdown.length() > maxMarkdown) {
            return Outcome.fail(VALIDATION, "markdown exceeds " + maxMarkdown + " characters");
        }
        final var requestedIds = idsOrReject(threadIds);
        if (requestedIds == null) {
            return Outcome.fail(VALIDATION, "threadIds is required");
        }
        return messages.exclusive(() -> summaryHoldingLock(principal, allowed.value().resource().slug(), channelId,
                markdown, requestedIds, supersedes));
    }

    private Outcome<ChannelSummary> summaryHoldingLock(final AuthPrincipal principal, final String slug,
            final String channelId, final String markdown, final List<String> requestedIds, final String supersedes) {
        final var all = messages.load(channelId, true);
        if (all.wasError()) {
            return Outcome.fail(INTERNAL, "Failed to read messages");
        }
        final var coveredThreads = new ArrayList<String>();
        final var coveredMessages = new ArrayList<AetherPersisted<MessageDto>>();
        for (final var requested : requestedIds) {
            final var members = thread(all.response(), requested);
            if (members == null) {
                return Outcome.fail(VALIDATION, "Unknown thread " + requested);
            }
            final var rootId = rootOf(members).metadata().id();
            if (!coveredThreads.contains(rootId)) {
                coveredThreads.add(rootId);
            }
            for (final var member : members) {
                final var memberId = member.metadata().id();
                final var seen = coveredMessages.stream().anyMatch(existing -> existing.metadata().id().equals(memberId));
                if (!seen) {
                    coveredMessages.add(member);
                }
            }
        }
        coveredMessages.sort(OLDEST_FIRST);
        final var messageIds = coveredMessages.stream().map(message -> message.metadata().id()).toList();
        if (!IdList.fits(messageIds) || !IdList.fits(coveredThreads)) {
            return Outcome.fail(VALIDATION, "summary covers more messages than the record can store");
        }
        final var existing = messages.loadBucket(channelId, Bucket.SUMMARY);
        if (existing.wasError()) {
            return Outcome.fail(INTERNAL, "Failed to read summaries");
        }
        final var linkProblem = supersedesProblem(supersedes, existing.response(), channelId);
        if (linkProblem != null) {
            return Outcome.fail(VALIDATION, linkProblem);
        }
        final var previous = blankToNull(supersedes) == null
                ? currentId(existing.response())
                : supersedes.trim();
        final var dto = new MessageDto(channelId, null, null, principal.agentId().toString(), markdown, "markdown",
                Boolean.FALSE, null, null, MessageDto.KIND_SYSTEM, Boolean.TRUE, Boolean.FALSE,
                IdList.join(messageIds), IdList.join(coveredThreads), previous, Boolean.TRUE, null, null, null,
                null);
        if (messages.beginWrite().wasError()) {
            return Outcome.fail(INTERNAL, "Failed to store summary");
        }
        final var created = messages.store().create(e -> { }, AetherPrincipal.system(), dto);
        if (created.wasError()) {
            return Outcome.fail(INTERNAL, "Failed to store summary");
        }
        if (messages.observeWrite(created.response()).wasError()) {
            return Outcome.fail(INTERNAL, "Failed to index summary");
        }
        for (final var prior : existing.response()) {
            if (prior.resource().isPinned() && !unpin(prior)) {
                return Outcome.fail(INTERNAL, "Failed to unpin the previous summary");
            }
        }
        return Outcome.ok(toSummary(slug, created.response(), List.of()));
    }

    @Override
    public Outcome<ChannelSummary> getSummary(final AuthPrincipal principal, final String channelId,
            final String summaryId) {
        final var channel = readableChannel(principal, channelId);
        if (!channel.succeeded()) {
            return Outcome.fail(channel.code(), channel.message());
        }
        final var loaded = messages.loadBucket(channelId, Bucket.SUMMARY);
        if (loaded.wasError()) {
            return Outcome.fail(INTERNAL, "Failed to read summaries");
        }
        final var summaries = new ArrayList<>(loaded.response());
        summaries.sort(OLDEST_FIRST.reversed());
        if (summaryId != null && !summaryId.isBlank()) {
            for (final var summary : summaries) {
                if (summaryId.equals(summary.metadata().id())) {
                    return Outcome.ok(toSummary(channel.value().resource().slug(), summary, List.of()));
                }
            }
            return Outcome.fail(NOT_FOUND, NO_SUMMARY);
        }
        AetherPersisted<MessageDto> current = null;
        for (final var summary : summaries) {
            if (summary.resource().isPinned()) {
                current = summary;
                break;
            }
        }
        if (current == null) {
            return Outcome.fail(NOT_FOUND, NO_SUMMARY);
        }
        final var history = new ArrayList<SummaryVersion>();
        for (final var summary : summaries) {
            if (!summary.metadata().id().equals(current.metadata().id())) {
                history.add(version(summary));
            }
        }
        return Outcome.ok(toSummary(channel.value().resource().slug(), current, history));
    }

    @Override
    public Outcome<PinBatch> pinThreads(final AuthPrincipal principal, final String channelId,
            final List<String> threadIds, final boolean pinned) {
        final var allowed = requireArchive(principal, channelId);
        if (!allowed.succeeded()) {
            return Outcome.fail(allowed.code(), allowed.message());
        }
        final var requestedIds = idsOrReject(threadIds);
        if (requestedIds == null) {
            return Outcome.fail(VALIDATION, "threadIds is required");
        }
        return messages.exclusive(() -> pinHoldingLock(channelId, requestedIds, pinned));
    }

    private Outcome<PinBatch> pinHoldingLock(final String channelId, final List<String> requestedIds,
            final boolean pinned) {
        final var all = messages.load(channelId, true);
        if (all.wasError()) {
            return Outcome.fail(INTERNAL, "Failed to read messages");
        }
        final var changed = new ArrayList<String>();
        final var missing = new ArrayList<String>();
        final var seen = new HashSet<String>();
        for (final var requested : requestedIds) {
            final var members = thread(all.response(), requested);
            if (members == null) {
                missing.add(requested);
                continue;
            }
            final var root = rootOf(members);
            if (!seen.add(root.metadata().id())) {
                continue;
            }
            if (root.resource().isPinned() == pinned) {
                changed.add(root.metadata().id());
                continue;
            }
            if (messages.beginWrite().wasError()) {
                return Outcome.fail(INTERNAL, "Failed to update pin");
            }
            final var updated = messages.store().update(e -> { }, AetherPrincipal.system(), root.metadata().id(),
                    root.resource().withPinned(pinned), root.metadata().version(), UpdateOptions.defaults());
            if (updated.wasError() || messages.observeWrite(updated.response()).wasError()) {
                return Outcome.fail(INTERNAL, "Failed to update pin");
            }
            changed.add(root.metadata().id());
        }
        return Outcome.ok(new PinBatch(List.copyOf(changed), List.copyOf(missing)));
    }

    @Override
    public String replyRefusal(final String channelId, final String parentMessageId) {
        if (channelId == null || parentMessageId == null || parentMessageId.isBlank()) {
            return null;
        }
        final var parent = messages.read(parentMessageId);
        if (parent.wasError()) {
            return null;
        }
        final var message = parent.response().resource();
        if (!channelId.equals(message.channelId())) {
            return null;
        }
        if (message.isSummary()) {
            return "Cannot reply to a channel summary.";
        }
        if (message.isArchived()) {
            return ARCHIVED_REPLY;
        }
        final var rootId = message.threadRoot(parent.response().metadata().id());
        if (rootId.equals(parent.response().metadata().id())) {
            return null;
        }
        final var root = messages.read(rootId);
        if (root.wasError() || !channelId.equals(root.response().resource().channelId())) {
            return null;
        }
        if (root.response().resource().isArchived()) {
            return ARCHIVED_REPLY;
        }
        return null;
    }

    private Outcome<AetherPersisted<ChannelDto>> requireArchive(final AuthPrincipal principal,
            final String channelId) {
        final var grant = requireGrant(principal);
        if (!grant.succeeded()) {
            return Outcome.fail(grant.code(), grant.message());
        }
        final var channel = readableChannel(principal, channelId);
        if (channel.succeeded() && channel.value().resource().isArchived()) {
            return Outcome.fail(CONFLICT, "The channel is archived and read-only");
        }
        return channel;
    }

    private Outcome<Boolean> requireGrant(final AuthPrincipal principal) {
        if (principal == null) {
            return Outcome.fail(FORBIDDEN, CAPABILITY_REQUIRED);
        }
        final var agent = agents.get(principal.agentId());
        if (agent.wasError()
                || !authorization.hasArchiveGrant(principal, agent.response().resource().capabilities())) {
            return Outcome.fail(FORBIDDEN, CAPABILITY_REQUIRED);
        }
        return Outcome.ok(Boolean.TRUE);
    }

    private Outcome<AetherPersisted<ChannelDto>> readableChannel(final AuthPrincipal principal,
            final String channelId) {
        if (principal == null) {
            return Outcome.fail(FORBIDDEN, "Private channel access denied");
        }
        final var parsed = ExceptionalSupplier.of(() -> UUID.fromString(channelId)).execute();
        if (parsed.wasError()) {
            return Outcome.fail(NOT_FOUND, "Channel not found");
        }
        final var found = channels.get(parsed.response());
        if (found.wasError() || Boolean.TRUE.equals(found.response().resource().deleted())) {
            return Outcome.fail(NOT_FOUND, "Channel not found");
        }
        final var channel = found.response();
        final var isPublic = PUBLIC_VISIBILITY.equals(channel.resource().visibility());
        if (!authorization.canAccessChannel(principal, channel.metadata().id(), isPublic)) {
            return Outcome.fail(FORBIDDEN, "Private channel access denied");
        }
        return Outcome.ok(channel);
    }

    private boolean setArchived(final List<AetherPersisted<MessageDto>> members, final boolean archived) {
        for (final var member : members) {
            if (member.resource().isArchived() == archived) {
                continue;
            }
            if (messages.beginWrite().wasError()) {
                return false;
            }
            final var updated = messages.store().update(e -> { }, AetherPrincipal.system(), member.metadata().id(),
                    member.resource().withArchived(archived), member.metadata().version(), UpdateOptions.defaults());
            if (updated.wasError() || messages.observeWrite(updated.response()).wasError()) {
                return false;
            }
        }
        return true;
    }

    private boolean unpin(final AetherPersisted<MessageDto> summary) {
        if (messages.beginWrite().wasError()) {
            return false;
        }
        final var updated = messages.store().update(e -> { }, AetherPrincipal.system(), summary.metadata().id(),
                summary.resource().withPinned(false), summary.metadata().version(), UpdateOptions.defaults());
        return updated.wasNoError() && messages.observeWrite(updated.response()).wasNoError();
    }

    private static List<String> idsOrReject(final List<String> threadIds) {
        if (threadIds == null) {
            return null;
        }
        final var ids = distinct(threadIds);
        return ids.isEmpty() ? null : ids;
    }

    private boolean recordAudit(final String channelId, final AuthPrincipal principal, final String action,
            final List<String> threadIds, final String summaryId) {
        final var joined = IdList.join(threadIds);
        if (joined == null || !IdList.fits(threadIds)) {
            return false;
        }
        final var dto = new ArchiveAuditDto(channelId, principal.agentId().toString(), action, joined, summaryId);
        return audits.create(e -> { }, AetherPrincipal.system(), dto).wasNoError();
    }

    private static Map<String, List<AetherPersisted<MessageDto>>> group(
            final List<AetherPersisted<MessageDto>> messages) {
        final var grouped = new LinkedHashMap<String, List<AetherPersisted<MessageDto>>>();
        for (final var message : messages) {
            if (message.resource().isSummary()) {
                continue;
            }
            final var root = message.resource().threadRoot(message.metadata().id());
            grouped.computeIfAbsent(root, key -> new ArrayList<>()).add(message);
        }
        return grouped;
    }

    private static List<AetherPersisted<MessageDto>> thread(final List<AetherPersisted<MessageDto>> messages,
            final String anyId) {
        AetherPersisted<MessageDto> named = null;
        for (final var message : messages) {
            if (anyId.equals(message.metadata().id())) {
                named = message;
                break;
            }
        }
        if (named == null || named.resource().isSummary()) {
            return null;
        }
        final var rootId = named.resource().threadRoot(named.metadata().id());
        final var members = new ArrayList<AetherPersisted<MessageDto>>();
        for (final var message : messages) {
            if (rootId.equals(message.resource().threadRoot(message.metadata().id()))) {
                members.add(message);
            }
        }
        return members;
    }

    private static AetherPersisted<MessageDto> rootOf(final List<AetherPersisted<MessageDto>> members) {
        for (final var member : members) {
            if (member.metadata().id().equals(member.resource().threadRoot(member.metadata().id()))) {
                return member;
            }
        }
        return members.isEmpty() ? null : members.get(0);
    }

    private static Instant lastActivity(final List<AetherPersisted<MessageDto>> members) {
        Instant latest = members.get(0).metadata().createdAt();
        for (final var member : members) {
            if (member.metadata().createdAt().isAfter(latest)) {
                latest = member.metadata().createdAt();
            }
        }
        return latest;
    }

    private static boolean allArchived(final List<AetherPersisted<MessageDto>> members) {
        for (final var member : members) {
            if (!member.resource().isArchived()) {
                return false;
            }
        }
        return true;
    }

    private static boolean anyArchived(final List<AetherPersisted<MessageDto>> members) {
        for (final var member : members) {
            if (member.resource().isArchived()) {
                return true;
            }
        }
        return false;
    }

    private static String currentId(final List<AetherPersisted<MessageDto>> summaries) {
        AetherPersisted<MessageDto> newest = null;
        for (final var summary : summaries) {
            if (!summary.resource().isPinned()) {
                continue;
            }
            if (newest == null || summary.metadata().createdAt().isAfter(newest.metadata().createdAt())) {
                newest = summary;
            }
        }
        return newest == null ? null : newest.metadata().id();
    }

    private static String supersedesProblem(final String supersedes, final List<AetherPersisted<MessageDto>> summaries,
            final String channelId) {
        if (supersedes == null || supersedes.isBlank()) {
            return null;
        }
        if (supersedes.length() > 64) {
            return "supersedes must be a summary id";
        }
        for (final var summary : summaries) {
            if (supersedes.equals(summary.metadata().id()) && channelId.equals(summary.resource().channelId())
                    && summary.resource().isSummary()) {
                return null;
            }
        }
        return "supersedes does not name a summary in this channel";
    }

    private static ChannelSummary toSummary(final String slug, final AetherPersisted<MessageDto> summary,
            final List<SummaryVersion> history) {
        final var body = summary.resource();
        return new ChannelSummary(summary.metadata().id(), slug, body.body(), IdList.split(body.summaryThreads()),
                IdList.split(body.summaryOf()), body.supersedes(), summary.metadata().createdAt().toString(),
                body.authorAgentId(), body.isPinned(), history);
    }

    private static SummaryVersion version(final AetherPersisted<MessageDto> summary) {
        final var body = summary.resource();
        return new SummaryVersion(summary.metadata().id(), summary.metadata().createdAt().toString(),
                body.authorAgentId(), IdList.split(body.summaryThreads()), IdList.split(body.summaryOf()));
    }

    private static List<String> distinct(final List<String> ids) {
        final var ordered = new LinkedHashSet<String>();
        for (final var id : ids) {
            if (id != null && !id.isBlank()) {
                ordered.add(id.trim());
            }
        }
        return List.copyOf(ordered);
    }

    private static int cap(final int limit) {
        if (limit <= 0) {
            return DEFAULT_LIMIT;
        }
        return Math.min(limit, MAX_LIMIT);
    }

    private static String inactiveProblem(final int inactiveDays) {
        if (inactiveDays < 0 || inactiveDays > MAX_INACTIVE_DAYS) {
            return "inactiveDays must be between 0 and " + MAX_INACTIVE_DAYS;
        }
        return null;
    }

    private static String idProblem(final String id, final String field) {
        if (id == null || id.isBlank()) {
            return null;
        }
        if (id.length() > 64) {
            return field + " is too long";
        }
        return null;
    }

    private static String blankToNull(final String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        return value.trim();
    }
}
