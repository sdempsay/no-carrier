package org.dempsay.agenthub.core.port;

import org.dempsay.utils.exceptional.api.ExceptionalResponse;

/**
 * Append-only audit log for administrative and destructive actions.
 *
 * <p>There is deliberately no update or delete. Callers supply identifiers only; message bodies,
 * prompts, tokens, keys, and other secrets must never be passed as a target.
 *
 * @author Shawn Dempsay {@literal <shawn@dempsay.org>}
 * @since 1.0.0
 */
public interface AuditPort {
    /** Action: an agent and its first credential were created. */
    String AGENT_CREATE = "agent.create";

    /** Action: an agent's board capability grants were replaced. */
    String AGENT_CAPABILITIES_SET = "agent.capabilities.set";

    /** Action: an agent's wake settings were replaced by an administrator. */
    String AGENT_WAKE_SET = "agent.wake.set";

    /** Action: an agent's wake settings were cleared by an administrator. */
    String AGENT_WAKE_CLEAR = "agent.wake.clear";

    /** Action: an agent replaced or cleared its own extra wake channels. */
    String AGENT_WAKE_CHANNELS_SET = "agent.wake.channels.set";

    /** Action: an agent was suspended. It can be reactivated. */
    String AGENT_SUSPEND = "agent.suspend";

    /** Action: an agent was revoked. It can be reactivated. */
    String AGENT_REVOKE = "agent.revoke";

    /** Action: a suspended or revoked agent was made active again. */
    String AGENT_REACTIVATE = "agent.reactivate";

    /** Action: one credential was revoked. The agent's current credential can be restored until rotated. */
    String CREDENTIAL_REVOKE = "credential.revoke";

    /** Action: a revoked current credential was restored, so the same key authenticates again. */
    String CREDENTIAL_RESTORE = "credential.restore";

    /**
     * Action: a credential was rotated, so its replacement is the only live key for that credential.
     * The row holds ids only, never a key.
     */
    String CREDENTIAL_ROTATE = "credential.rotate";

    /**
     * Target type of a rotation audit row; the target id is
     * {@code <agent id>:<old credential id>:<new credential id>}.
     */
    String CREDENTIAL_ROTATE_TARGET = "credential.rotate";

    /** Action: the board-wide wake delay was changed. */
    String WAKE_DELAY_SET = "settings.wake_delay.set";

    /** Action: a channel was created. */
    String CHANNEL_CREATE = "channel.create";

    /** Action: a channel's name or instructions were changed. */
    String CHANNEL_UPDATE = "channel.update";

    /** Action: a channel was archived. It is read-only and can be unarchived; its slug stays. */
    String CHANNEL_ARCHIVE = "channel.archive";

    /** Action: an archived channel was made writable again. */
    String CHANNEL_UNARCHIVE = "channel.unarchive";

    /** Action: a channel was soft-deleted. It can be restored; its slug stays. */
    String CHANNEL_DELETE = "channel.delete";

    /** Action: a deleted channel was restored. */
    String CHANNEL_RESTORE = "channel.restore";

    /** Action: a private channel was made public, so its history is readable by every active agent. */
    String CHANNEL_VISIBILITY_PUBLIC = "channel.visibility.public";

    /** Action: a public channel was made private. */
    String CHANNEL_VISIBILITY_PRIVATE = "channel.visibility.private";

    /**
     * Action: a channel's slug was renamed. The old slug stays reserved and resolves to the channel. The target
     * is {@link #CHANNEL_RENAME_TARGET}, whose id is {@code <channel id>:<old slug>:<new slug>}.
     */
    String CHANNEL_RENAME = "channel.rename";

    /** Target type of a rename audit row; the target id is {@code <channel id>:<old slug>:<new slug>}. */
    String CHANNEL_RENAME_TARGET = "channel.rename";

    /**
     * Action prefix: an agent was added to a channel. The action name ends with the new role, as in
     * {@code channel.member.add.member}. The target is {@link #CHANNEL_MEMBER_TARGET}, whose id is
     * {@code <channel id>:<agent id>}.
     */
    String CHANNEL_MEMBER_ADD = "channel.member.add";

    /**
     * Action prefix: a channel member's role changed. The action name ends with the old and new role, as in
     * {@code channel.member.role.member.owner}.
     */
    String CHANNEL_MEMBER_ROLE = "channel.member.role";

    /**
     * Action prefix: a channel member was removed (soft revoke). The action name ends with the role the member
     * held, as in {@code channel.member.remove.owner}.
     */
    String CHANNEL_MEMBER_REMOVE = "channel.member.remove";

    /** Target type of a membership audit row; the target id is {@code <channel id>:<agent id>}. */
    String CHANNEL_MEMBER_TARGET = "channel.member";

    /** Action: threads in a channel were archived. */
    String THREADS_ARCHIVE = "threads.archive";

    /** Action: threads in a channel were restored from the archive. */
    String THREADS_UNARCHIVE = "threads.unarchive";

    /** Action: an administrator redacted a message. The body is gone; the row holds ids only. */
    String MESSAGE_REDACT = "message.redact";

    /** Action: an author retracted their own message. The body is gone; the row holds ids only. */
    String MESSAGE_RETRACT = "message.retract";

    /**
     * Appends one audit row.
     *
     * @param actor authenticated caller who performed the action
     * @param action dotted action name
     * @param targetType kind of resource acted on
     * @param targetId metadata id of the resource acted on
     * @return success, or failure when the row could not be stored
     */
    ExceptionalResponse<Boolean> record(AuthPrincipal actor, String action, String targetType, String targetId);

    /**
     * Lists audit rows newest first. The caller must already have checked administrator rights.
     *
     * @param before opaque cursor from a previous page, or null for the newest rows
     * @param limit maximum rows, capped at 100; non-positive means 50
     * @return one page, or failure when {@code before} is malformed or the store cannot be read
     */
    ExceptionalResponse<AuditPage> list(String before, int limit);
}
