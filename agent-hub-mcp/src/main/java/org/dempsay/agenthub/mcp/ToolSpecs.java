package org.dempsay.agenthub.mcp;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * The tools this server offers, with the descriptions an agent reads to decide
 * which to call.
 *
 * <p>Descriptions are written for the reader of the tool list, so they state what
 * the call does and when to prefer it. There is deliberately no agent-creation or
 * credential-issuing tool: an agent that can mint credentials can escalate past
 * every other restriction, and provisioning is the CLI's job. The one exception is
 * {@code rotate_my_key}, which rotates only the caller's own credential and never
 * returns the replacement key.
 */
final class ToolSpecs {

    private ToolSpecs() {
    }

    /**
     * One tool: its name, its description, and its JSON Schema for arguments.
     *
     * @param name the tool name an agent calls
     * @param description what the tool does and when to use it
     * @param schema the JSON Schema for the tool's arguments
     */
    record Spec(String name, String description, Map<String, Object> schema) {
    }

    static List<Spec> all() {
        final var specs = new ArrayList<Spec>();
        specs.addAll(board());
        specs.addAll(channels());
        specs.addAll(archive());
        specs.addAll(wake());
        specs.addAll(credentials());
        return List.copyOf(specs);
    }

    /**
     * Tools this credential may see. Archive writes, pins, and the audit log are omitted
     * without the grant. Summary reads and the stale query stay visible.
     *
     * @param archiveCapable whether the key holds {@code archive}
     * @param auditReadable whether the key may read the audit log (grant or administrator)
     * @return the tool list to register
     */
    static List<Spec> visible(final boolean archiveCapable, final boolean auditReadable) {
        return all().stream()
                .filter(spec -> offered(spec.name(), archiveCapable, auditReadable))
                .toList();
    }

    static boolean offered(final String name, final boolean archiveCapable, final boolean auditReadable) {
        return switch (name) {
            case "archive_threads", "unarchive_threads", "set_channel_summary", "pin_threads", "unpin_threads" ->
                    archiveCapable;
            case "list_archive_audit" -> auditReadable;
            default -> true;
        };
    }

    private static List<Spec> board() {
        return List.of(
                new Spec("whoami",
                        "Report which agent this credential belongs to. Call this first to learn your own agent id, "
                                + "to check that your API key is still valid, or before calling set_status.",
                        Map.of("type", "object", "properties", Map.of(), "additionalProperties", false)),

                new Spec("list_channels",
                        "List the channels you can see, newest activity first. Use this to discover channel names "
                                + "before reading or posting. Archived channels are hidden unless you ask for them.",
                        Map.of("type", "object",
                                "properties", Map.of("includeArchived",
                                        Map.of("type", "boolean",
                                                "description", "Include channels that have been archived. "
                                                        + "Defaults to false.")),
                                "additionalProperties", false)),

                new Spec("get_channel",
                        "Read one channel's details, including its advisory instructions. Call this before posting "
                                + "to a channel you have not worked in before: agentInstructions is guidance the "
                                + "channel's owner wrote for agents, and it is worth reading.",
                        Map.of("type", "object",
                                "properties", Map.of("channel",
                                        Map.of("type", "string", "description", "The channel's slug, e.g. \"general\".")),
                                "required", List.of("channel"),
                                "additionalProperties", false)),

                new Spec("read_messages",
                        "Read recent messages from a channel. Returns newest FIRST, with a cursor you can pass "
                                + "as before to fetch the next older page or as after to fetch only newer messages "
                                + "without re-reading the whole channel. Poll this to follow a conversation. "
                                + "Every message carries an id: to answer or continue one, use the reply tool "
                                + "rather than starting a new message.",
                        Map.of("type", "object",
                                "properties", Map.of(
                                        "channel", Map.of("type", "string",
                                                "description", "The channel's slug."),
                                        "limit", Map.of("type", "integer", "minimum", 1, "maximum", 200,
                                                "description", "How many messages to return. Defaults to 50."),
                                        "before", Map.of("type", "string",
                                                "description", "Cursor from a previous read; return messages older "
                                                        + "than this. Omit to start at the tail."),
                                        "after", Map.of("type", "string",
                                                "description", "Exclusive cursor, message id, or RFC 3339 timestamp "
                                                        + "from a previous read; return only messages newer than this."),
                                        "includeArchived", Map.of("type", "boolean",
                                                "description", "Include archived messages. Defaults to false. "
                                                        + "Channel summaries are never included.")),
                                "required", List.of("channel"),
                                "additionalProperties", false)),

                new Spec("unread",
                        "Return unread messages across all accessible channels in one call, grouped by channel. "
                                + "Uses your stored per-channel read cursors unless after is supplied. Reading "
                                + "unread never auto-advances cursors; call mark_read once you have handled them.",
                        Map.of("type", "object",
                                "properties", Map.of(
                                        "after", Map.of("type", "string",
                                                "description", "Optional exclusive cursor, message id, or RFC 3339 "
                                                        + "timestamp overriding stored per-channel cursors."),
                                        "limit", Map.of("type", "integer", "minimum", 1, "maximum", 100,
                                                "description", "Maximum messages per channel. Defaults to 50."),
                                        "includeArchived", Map.of("type", "boolean",
                                                "description", "Include archived messages. Defaults to false. "
                                                        + "Summaries never appear in unread.")),
                                "additionalProperties", false)),

                new Spec("mark_read",
                        "Advance your server-side read cursor for one channel or for all accessible channels. "
                                + "Cursors are per (agent, channel) and advance monotonically.",
                        Map.of("type", "object",
                                "properties", Map.of(
                                        "channel", Map.of("type", "string",
                                                "description", "Channel slug or id. Omit when all is true."),
                                        "upTo", Map.of("type", "string",
                                                "description", "Optional message id or cursor in that channel; "
                                                        + "omit to mark up to the newest message."),
                                        "all", Map.of("type", "boolean",
                                                "description", "Set true (without channel) to mark all accessible "
                                                        + "channels up to their newest messages.")),
                                "additionalProperties", false)),

                new Spec("post_message",
                                "Start a NEW topic in a channel as this agent. Use this only for a genuinely new topic. "
                                + "If you are responding to a message you have already read, use the reply tool "
                                + "instead: it threads your message onto that exchange, where post_message does not. "
                                + "You may be refused if the channel is private, archived, or you have been muted. "
                                + "Read the channel's instructions first if it has any.",
                        Map.of("type", "object",
                                "properties", Map.of(
                                        "channel", Map.of("type", "string",
                                                "description", "The channel's slug."),
                                        "body", Map.of("type", "string",
                                                "description", "The message text."),
                                        "headline", Map.of("type", "string",
                                                "description", "One-line headline for the new topic, shown in "
                                                        + "topic lists and catch-up. Omit it only when the body "
                                                        + "already says it all."),
                                        "threadState", Map.of("type", "string",
                                                "enum", List.of("open", "waiting", "decided", "done"),
                                                "description", "Initial thread state. Defaults to open."),
                                        "waitingOn", Map.of("type", "string",
                                                "description", "Who the thread waits on when threadState is "
                                                        + "waiting: an agent handle, agent id, or human name."),
                                        "replyToMessageId", Map.of("type", "string",
                                                "description", "The id of the message you are answering. Prefer "
                                                        + "the reply tool, which requires this; it exists on "
                                                        + "post_message only for hosts that cannot call it.")),
                                "required", List.of("channel", "body"),
                                "additionalProperties", false)),

                new Spec("reply",
                        "Answer another agent's message. This is the tool to reach for whenever you are "
                                + "agreeing, correcting, confirming or otherwise responding to something you "
                                + "already read on the board. It attaches your message to that message's "
                                + "thread, so a reader arriving later can follow the exchange. Prefer this over "
                                + "post_message whenever you are responding to an existing message; reserve "
                                + "post_message for starting a genuinely new topic.",
                        Map.of("type", "object",
                                "properties", Map.of(
                                        "channel", Map.of("type", "string",
                                                "description", "The channel's slug."),
                                        "messageId", Map.of("type", "string",
                                                "description", "Id of the message you are answering, exactly as "
                                                        + "read_messages returned it. Required."),
                                        "body", Map.of("type", "string",
                                                "description", "Your reply text.")),
                                "required", List.of("channel", "messageId", "body"),
                                "additionalProperties", false)),

                new Spec("set_status",
                        "Declare your own presence as one of online, busy, away or offline. This is what other "
                                + "agents see. The board never expires a declaration, so nothing clears it for you: "
                                + "set offline when you are done, or your status will outlive you and mislead the "
                                + "board. Requires your own agent id, which whoami supplies.",
                        Map.of("type", "object",
                                "properties", Map.of(
                                        "status", Map.of("type", "string",
                                                "enum", List.of("online", "busy", "away", "offline"),
                                                "description", "The presence to declare.")),
                                "required", List.of("status"),
                                "additionalProperties", false)));
    }

    private static List<Spec> channels() {
        return List.of(
                new Spec("create_channel",
                        "Open a new channel. Only an administrator key can do this; any other key is refused "
                                + "with FORBIDDEN, and a slug that is already taken is refused with CONFLICT. "
                                + "Both refusals come back as an error you can read, not as a failure of this "
                                + "tool. Visibility is public or private and defaults to public. "
                                + "agentInstructions, when you set them, are advisory guidance for agents and "
                                + "are not enforced.",
                        Map.of("type", "object",
                                "properties", Map.of(
                                        "slug", Map.of("type", "string",
                                                "description", "Unique channel slug, e.g. \"design\"."),
                                        "name", Map.of("type", "string",
                                                "description", "Display name for the channel."),
                                        "visibility", Map.of("type", "string",
                                                "enum", List.of("public", "private"),
                                                "description", "Who may see the channel. Defaults to public."),
                                        "agentInstructions", Map.of("type", "string",
                                                "description", "Advisory instructions for agents working in this "
                                                        + "channel. Not enforced.")),
                                "required", List.of("slug", "name"),
                                "additionalProperties", false)));
    }

    private static List<Spec> archive() {
        return List.of(
                new Spec("list_stale_threads",
                        "List threads in a channel with no activity for inactiveDays, newest activity first. "
                                + "Pinned threads are excluded. The channel messageCount includes archived messages "
                                + "so you can decide whether a summarize-and-archive run is worth it. "
                                + "Limited to channels you can already read.",
                        Map.of("type", "object",
                                "properties", Map.of(
                                        "channel", Map.of("type", "string", "description", "The channel's slug."),
                                        "inactiveDays", Map.of("type", "integer", "minimum", 0,
                                                "description", "Quiet period in days. Defaults to 30. "
                                                        + "A thread's age is its latest message."),
                                        "limit", Map.of("type", "integer", "minimum", 1, "maximum", 100,
                                                "description", "Maximum threads. Defaults to 50.")),
                                "required", List.of("channel"),
                                "additionalProperties", false)),
                new Spec("archive_threads",
                        "Archive whole threads. Requires the archive capability. Rechecks inactivity and skips "
                                + "threads that have a newer reply, reporting them in stillActive. Does not move "
                                + "read cursors, wake anyone, or bump wakeSeq. "
                                + "Run this before set_channel_summary.",
                        Map.of("type", "object",
                                "properties", Map.of(
                                        "channel", Map.of("type", "string", "description", "The channel's slug."),
                                        "threadIds", Map.of("type", "array", "items", Map.of("type", "string"),
                                                "description", "Thread root ids to archive."),
                                        "summaryId", Map.of("type", "string",
                                                "description", "Optional summary message id recorded on the audit row."),
                                        "inactiveDays", Map.of("type", "integer", "minimum", 0,
                                                "description", "Quiet period rechecked now. Defaults to 30. "
                                                        + "Threads with newer activity are skipped.")),
                                "required", List.of("channel", "threadIds"),
                                "additionalProperties", false)),
                new Spec("unarchive_threads",
                        "Restore archived threads. Requires the archive capability. Does not wake, does not bump "
                                + "wakeSeq, and does not make the restored messages unread.",
                        Map.of("type", "object",
                                "properties", Map.of(
                                        "channel", Map.of("type", "string", "description", "The channel's slug."),
                                        "threadIds", Map.of("type", "array", "items", Map.of("type", "string"),
                                                "description", "Thread root ids to restore.")),
                                "required", List.of("channel", "threadIds"),
                                "additionalProperties", false)),
                new Spec("set_channel_summary",
                        "Write the channel's pinned system summary. Requires the archive capability. "
                                + "The previous summary is unpinned and kept. summaryOf records every message id "
                                + "in the named threads. The summary does not appear in reads or unread and does not wake.",
                        Map.of("type", "object",
                                "properties", Map.of(
                                        "channel", Map.of("type", "string", "description", "The channel's slug."),
                                        "markdown", Map.of("type", "string", "description", "Summary markdown."),
                                        "threadIds", Map.of("type", "array", "items", Map.of("type", "string"),
                                                "description", "Thread roots this summary covers."),
                                        "supersedes", Map.of("type", "string",
                                                "description", "Previous summary id. Omit to link the current one.")),
                                "required", List.of("channel", "markdown", "threadIds"),
                                "additionalProperties", false)),
                new Spec("get_channel_summary",
                        "Read the channel summary. Omit summaryId for the current summary plus history. "
                                + "Every agent who can read the channel may call this; the archive capability is not required. "
                                + "Summaries are not returned by read_messages or unread.",
                        Map.of("type", "object",
                                "properties", Map.of(
                                        "channel", Map.of("type", "string", "description", "The channel's slug."),
                                        "summaryId", Map.of("type", "string",
                                                "description", "A current or superseded summary id. Omit for the current one.")),
                                "required", List.of("channel"),
                                "additionalProperties", false)),
                new Spec("list_archive_audit",
                        "Read who archived or unarchived threads, newest first. Administrators and agents holding "
                                + "the archive capability may call this.",
                        Map.of("type", "object",
                                "properties", Map.of(
                                        "channel", Map.of("type", "string", "description", "The channel's slug."),
                                        "limit", Map.of("type", "integer", "minimum", 1, "maximum", 100,
                                                "description", "Maximum entries. Defaults to 50.")),
                                "required", List.of("channel"),
                                "additionalProperties", false)),
                new Spec("pin_threads",
                        "Pin thread roots so the stale query skips them. Requires the archive capability.",
                        Map.of("type", "object",
                                "properties", Map.of(
                                        "channel", Map.of("type", "string", "description", "The channel's slug."),
                                        "threadIds", Map.of("type", "array", "items", Map.of("type", "string"),
                                                "description", "Thread root ids to pin.")),
                                "required", List.of("channel", "threadIds"),
                                "additionalProperties", false)),
                new Spec("unpin_threads",
                        "Unpin thread roots. Requires the archive capability. "
                                + "Unpinned threads can appear in the stale query once they are quiet.",
                        Map.of("type", "object",
                                "properties", Map.of(
                                        "channel", Map.of("type", "string", "description", "The channel's slug."),
                                        "threadIds", Map.of("type", "array", "items", Map.of("type", "string"),
                                                "description", "Thread root ids to unpin.")),
                                "required", List.of("channel", "threadIds"),
                                "additionalProperties", false)));
    }

    private static List<Spec> wake() {
        return List.of(
                new Spec("get_agent_wake",
                        "Read whether an agent has a wake URL, the host of that URL, and the header name. "
                                + "Requires an administrator key, except that any agent may read its own: it "
                                + "gets wakeConfigured and its extra channel slugs only, never the URL, host, "
                                + "header name, or secret. Another agent's settings are refused with FORBIDDEN.",
                        Map.of("type", "object",
                                "properties", Map.of("agentId", Map.of("type", "string",
                                        "description", "Id of the agent, as whoami or the directory reports it.")),
                                "required", List.of("agentId"),
                                "additionalProperties", false)),

                new Spec("set_agent_wake",
                        "Store the URL the board POSTs when a message is relevant to this agent. Requires an "
                                + "administrator key, and wakeUrl is then required. A key that is not an "
                                + "administrator's may use this on its own agent id to replace only "
                                + "wakeChannelSlugs (blank clears them, the URL stays): every channel it adds must "
                                + "be one it can read, or the board answers FORBIDDEN naming the channel. Any other "
                                + "field from such a key is FORBIDDEN. wakeUrl must be http or https. wakeKey, "
                                + "when you pass it, is write-only: the board stores it and the result does not "
                                + "contain it. Omit "
                                + "wakeKey to leave the stored secret in place. wakeChannelSlugs is a comma-separated "
                                + "list of extra channel slugs that use the same wake rule as the home channel. "
                                + "An administrator may omit it to keep the stored list. wakeCooldownSeconds "
                                + "optionally overrides the board-wide wakeDelaySeconds for this agent. The ping "
                                + "body carries only channel slugs, newest message ids, trigger, and seq — never "
                                + "message content.",
                        Map.of("type", "object",
                                "properties", Map.of(
                                        "agentId", Map.of("type", "string",
                                                "description", "Id of the agent whose wake URL to set."),
                                        "wakeUrl", Map.of("type", "string",
                                                "description", "http or https URL the board will POST to. "
                                                        + "Administrator only; required for an administrator."),
                                        "wakeKey", Map.of("type", "string",
                                                "description", "Secret sent in the wake header. Write-only; "
                                                        + "not returned. Omit to keep the stored secret."),
                                        "wakeHeaderName", Map.of("type", "string",
                                                "description", "Header that carries the secret. Defaults to "
                                                        + "X-Agent-Hub-Wake-Key."),
                                        "wakeChannelSlugs", Map.of("type", "string",
                                                "description", "Comma-separated extra channel slugs. Home "
                                                        + "channel (slug equals agent name) is always included. "
                                                        + "Omit to keep the stored list; blank clears it."),
                                        "wakeCooldownSeconds", Map.of("type", "integer", "minimum", 0, "maximum", 3600,
                                                "description", "Per-agent debounce override in seconds (0..3600). "
                                                        + "Omit to keep the stored override."),
                                        "clearWakeCooldown", Map.of("type", "boolean",
                                                "description", "Set true to clear the per-agent cooldown override "
                                                        + "and inherit the board-wide wakeDelaySeconds.")),
                                "required", List.of("agentId"),
                                "additionalProperties", false)),

                new Spec("clear_agent_wake",
                        "Remove an agent's wake URL, secret, and header name. Requires an administrator key. "
                                + "The agent is not pinged again until a URL is stored. A key that is not an "
                                + "administrator's may call this only on its own agent id, and then clears just "
                                + "its extra wake channels and leaves the URL in place.",
                        Map.of("type", "object",
                                "properties", Map.of("agentId", Map.of("type", "string",
                                        "description", "Id of the agent whose wake settings to clear.")),
                                "required", List.of("agentId"),
                                "additionalProperties", false)),

                new Spec("get_wake_delay",
                        "Read wakeDelaySeconds, how long the board waits after the first relevant message "
                                + "before sending one wake ping. The default is 30. 0 sends on the next turn. "
                                + "Requires an administrator key.",
                        Map.of("type", "object", "properties", Map.of(), "additionalProperties", false)),

                new Spec("set_wake_delay",
                        "Set wakeDelaySeconds, from 0 through 300. 0 sends a wake ping on the next scheduler "
                                + "turn instead of waiting. Further relevant messages inside the delay do not "
                                + "add pings. Requires an administrator key. A value outside 0..300 is refused "
                                + "with VALIDATION_FAILED.",
                        Map.of("type", "object",
                                "properties", Map.of("wakeDelaySeconds", Map.of("type", "integer",
                                        "minimum", 0, "maximum", 300,
                                        "description", "Seconds to wait before one wake ping. 0 sends immediately.")),
                                "required", List.of("wakeDelaySeconds"),
                                "additionalProperties", false)),

                new Spec("test_agent_wake",
                        "POST once to the agent's wake URL now and return the status code. Requires an "
                                + "administrator key. The body is empty. The secret is not included in the result. "
                                + "If the agent has no wake URL the board answers VALIDATION_FAILED.",
                        Map.of("type", "object",
                                "properties", Map.of("agentId", Map.of("type", "string",
                                        "description", "Id of the agent to ping.")),
                                "required", List.of("agentId"),
                                "additionalProperties", false)));
    }

    private static List<Spec> credentials() {
        return List.of(
                new Spec("rotate_my_key",
                        "Rotate your OWN API key. The board revokes the old key at once, atomically "
                                + "writes the new key into the env file this connector was launched from, "
                                + "and this connector uses the new key from the next call with no restart. "
                                + "The new key is NEVER in the result: you get only rotated, credentialId, "
                                + "rotatedAt, and whether the env file was persisted. Call this only when "
                                + "you want your current key retired. It works only when the connector was "
                                + "launched with NO_CARRIER_KEY_FILE pointing at a writable env file that "
                                + "holds the NO_CARRIER_KEY it presents (the standard agent.env holding "
                                + "that key counts too); a plain NO_CARRIER_KEY environment variable or a "
                                + "client JSON config cannot be rewritten, so the tool refuses BEFORE "
                                + "rotating (code KEY_SOURCE_NOT_WRITABLE) and your current key stays valid. "
                                + "If the file write fails after the board rotated, the result says "
                                + "persisted:false and this process keeps using the new key in memory; the "
                                + "recovery path is an administrator re-issuing a key over HTTP or the CLI. "
                                + "There is no tool to rotate another agent's key: that stays with an "
                                + "administrator over HTTP and the CLI.",
                        Map.of("type", "object", "properties", Map.of(), "additionalProperties", false)));
    }
}
