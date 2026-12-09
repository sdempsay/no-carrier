package org.dempsay.agenthub.cli;

import java.io.PrintStream;
import java.util.List;
import java.util.Map;
import java.util.Objects;

import com.google.gson.JsonObject;

/**
 * Creates, lists, archives, deletes, restores, renames, and changes the visibility and members of channels on a
 * running board. Archive and delete are soft and undoable, and a channel's slug is never freed, nor is one it was
 * renamed away from.
 *
 * @author Shawn Dempsay {@literal <shawn@dempsay.org>}
 * @since 1.0.0
 */
final class ChannelAdminCommand {
    private static final List<String> CHANGES = List.of("archive", "unarchive", "delete", "restore");
    private static final Map<String, String> DONE = Map.of(
            "archive", "archived",
            "unarchive", "unarchived",
            "delete", "deleted",
            "restore", "restored");

    private final PrintStream out;

    private final PrintStream err;

    ChannelAdminCommand(final PrintStream out, final PrintStream err) {
        this.out = out;
        this.err = err;
    }

    int run(final String[] args) {
        if (args.length < 2 || isHelp(args[1])) {
            usage(args.length < 2);
            return args.length < 2 ? 2 : 0;
        }
        if (!"create".equals(args[1]) && !"list".equals(args[1]) && !"visibility".equals(args[1])
                && !"members".equals(args[1]) && !"rename".equals(args[1]) && !CHANGES.contains(args[1])) {
            err.println("agent-hub: unknown channel command '" + args[1] + "'");
            usage(true);
            return 2;
        }
        if (args.length > 2 && isHelp(args[2])) {
            usage(false);
            return 0;
        }
        if ("create".equals(args[1])) {
            return create(args);
        }
        if ("visibility".equals(args[1])) {
            return visibility(args);
        }
        if ("members".equals(args[1])) {
            return members(args);
        }
        if ("rename".equals(args[1])) {
            return rename(args);
        }
        return "list".equals(args[1]) ? list(args) : change(args);
    }

    private int visibility(final String[] args) {
        final var channel = option(args, "--channel");
        if (Objects.isNull(channel) || channel.isBlank()) {
            err.println("agent-hub: --channel is required");
            return 2;
        }
        final var visibility = option(args, "--visibility");
        if (!"public".equals(visibility) && !"private".equals(visibility)) {
            err.println("agent-hub: --visibility must be public or private");
            return 2;
        }
        final var key = adminKey(args);
        if (Objects.isNull(key)) {
            return 2;
        }
        final var answer = new BoardClient(base(args)).setChannelVisibility(key, channel.trim(), visibility,
                List.of(args).contains("--confirm"));
        if (answer.wasError()) {
            err.println("agent-hub: could not reach the board");
            return 1;
        }
        if (answer.response().status() >= 400) {
            err.println("agent-hub: " + BoardClient.describe(answer.response()));
            return 1;
        }
        final var body = answer.response().body();
        out.println("Channel '" + body.getAsJsonObject("channel").get("slug").getAsString() + "' is now "
                + visibility);
        if (body.has("notice")) {
            out.println(body.get("notice").getAsString());
        }
        return 0;
    }

    private int rename(final String[] args) {
        final var channel = option(args, "--channel");
        if (Objects.isNull(channel) || channel.isBlank()) {
            err.println("agent-hub: --channel is required");
            return 2;
        }
        final var newSlug = option(args, "--new-slug");
        if (Objects.isNull(newSlug) || newSlug.isBlank()) {
            err.println("agent-hub: --new-slug is required");
            return 2;
        }
        final var key = adminKey(args);
        if (Objects.isNull(key)) {
            return 2;
        }
        final var answer = new BoardClient(base(args)).renameChannel(key, channel.trim(), newSlug.trim(),
                option(args, "--name"));
        if (answer.wasError()) {
            err.println("agent-hub: could not reach the board");
            return 1;
        }
        if (answer.response().status() >= 400) {
            err.println("agent-hub: " + BoardClient.describe(answer.response()));
            return 1;
        }
        final var body = answer.response().body();
        out.println("Renamed channel '" + body.get("previousSlug").getAsString() + "' to '"
                + body.getAsJsonObject("channel").get("slug").getAsString()
                + "'; the old slug stays reserved and still resolves to it");
        return 0;
    }

    private int members(final String[] args) {
        final var action = args.length > 2 ? args[2] : "";
        if (!"list".equals(action) && !"add".equals(action) && !"remove".equals(action)) {
            err.println("agent-hub: members needs list, add, or remove");
            usage(true);
            return 2;
        }
        final var channel = option(args, "--channel");
        if (Objects.isNull(channel) || channel.isBlank()) {
            err.println("agent-hub: --channel is required");
            return 2;
        }
        final var agent = option(args, "--agent");
        if (!"list".equals(action) && (Objects.isNull(agent) || agent.isBlank())) {
            err.println("agent-hub: --agent is required");
            return 2;
        }
        final var role = Objects.isNull(option(args, "--role")) ? "member" : option(args, "--role");
        if ("add".equals(action) && !List.of("owner", "moderator", "member").contains(role)) {
            err.println("agent-hub: --role must be owner, moderator, or member");
            return 2;
        }
        final var key = adminKey(args);
        if (Objects.isNull(key)) {
            return 2;
        }
        final var client = new BoardClient(base(args));
        final var answer = switch (action) {
            case "list" -> client.listChannelMembers(key, channel.trim(), List.of(args).contains("--include-revoked"));
            case "add" -> client.setChannelMember(key, channel.trim(), agent.trim(), role);
            default -> client.removeChannelMember(key, channel.trim(), agent.trim());
        };
        if (answer.wasError()) {
            err.println("agent-hub: could not reach the board");
            return 1;
        }
        if (answer.response().status() >= 400) {
            err.println("agent-hub: " + BoardClient.describe(answer.response()));
            return 1;
        }
        final var body = answer.response().body();
        if ("list".equals(action)) {
            for (final var element : body.getAsJsonArray("members")) {
                final var member = element.getAsJsonObject();
                out.println(text(member, "agentId") + "  " + text(member, "role")
                        + (member.get("active").getAsBoolean() ? "" : "  removed " + text(member, "revokedAt")));
            }
            return 0;
        }
        final var member = body.getAsJsonObject("member");
        out.println("Agent " + text(member, "agentId") + ("add".equals(action)
                ? " is now " + text(member, "role") + " of '" : " was removed from '") + channel.trim() + "'");
        return 0;
    }

    private int change(final String[] args) {
        final var channel = option(args, "--channel");
        if (Objects.isNull(channel) || channel.isBlank()) {
            err.println("agent-hub: --channel is required");
            return 2;
        }
        final var key = adminKey(args);
        if (Objects.isNull(key)) {
            return 2;
        }
        final var answer = new BoardClient(base(args)).changeChannel(key, channel.trim(), args[1]);
        if (answer.wasError()) {
            err.println("agent-hub: could not reach the board");
            return 1;
        }
        if (answer.response().status() >= 400) {
            err.println("agent-hub: " + BoardClient.describe(answer.response()));
            return 1;
        }
        out.println("Channel '" + answer.response().body().get("slug").getAsString() + "' is now " + DONE.get(args[1]));
        return 0;
    }

    private int list(final String[] args) {
        final var key = adminKey(args);
        if (Objects.isNull(key)) {
            return 2;
        }
        final var includeArchived = List.of(args).contains("--include-archived");
        final var answer = new BoardClient(base(args)).listChannels(key, includeArchived);
        if (answer.wasError()) {
            err.println("agent-hub: could not reach the board");
            return 1;
        }
        if (answer.response().status() >= 400) {
            err.println("agent-hub: " + BoardClient.describe(answer.response()));
            return 1;
        }
        for (final var element : answer.response().body().getAsJsonArray("items")) {
            final var channel = element.getAsJsonObject();
            out.println(text(channel, "slug") + "  " + text(channel, "id") + "  " + text(channel, "visibility")
                    + (channel.get("archived").getAsBoolean() ? "  archived" : ""));
        }
        return 0;
    }

    private static String text(final JsonObject object, final String field) {
        return object.get(field).getAsString();
    }

    private int create(final String[] args) {
        final var slug = option(args, "--slug");
        final var name = option(args, "--name");
        final var key = adminKey(args);
        if (Objects.isNull(slug) || slug.isBlank()) {
            err.println("agent-hub: --slug is required");
            return 2;
        }
        if (Objects.isNull(name) || name.isBlank()) {
            err.println("agent-hub: --name is required");
            return 2;
        }
        if (Objects.isNull(key)) {
            return 2;
        }
        final var visibility = option(args, "--visibility");
        if (Objects.nonNull(visibility) && !"public".equals(visibility) && !"private".equals(visibility)) {
            err.println("agent-hub: --visibility must be public or private");
            return 2;
        }
        final var answer = new BoardClient(base(args)).createChannel(key, slug.trim(), name.trim(), visibility,
                option(args, "--instructions"));
        if (answer.wasError()) {
            err.println("agent-hub: could not reach the board");
            return 1;
        }
        if (answer.response().status() >= 400) {
            err.println("agent-hub: " + BoardClient.describe(answer.response()));
            return 1;
        }
        final var body = answer.response().body();
        out.println("Created channel '" + body.get("slug").getAsString() + "'");
        out.println("  id:          " + body.get("id").getAsString());
        out.println("  name:        " + body.get("name").getAsString());
        out.println("  visibility:  " + body.get("visibility").getAsString());
        return 0;
    }

    private String adminKey(final String[] args) {
        final var key = AgentHubCli.resolveAdminKey(option(args, "--key"));
        if (Objects.isNull(key)) {
            err.println("agent-hub: an administrator key is required");
            err.println("agent-hub: pass --key or set " + AgentHubCli.ADMIN_KEY_ENV + " or " + AgentHubCli.KEY_ENV);
            return null;
        }
        return key;
    }

    private String base(final String[] args) {
        return AgentHubCli.resolveBase(option(args, "--base"));
    }

    private void usage(final boolean error) {
        final var stream = error ? err : out;
        stream.println("Usage: agent-hub admin channel create --slug SLUG --name NAME [options]");
        stream.println("       agent-hub admin channel archive|unarchive|delete|restore --channel ID_OR_SLUG");
        stream.println("       agent-hub admin channel list [--include-archived]");
        stream.println("       agent-hub admin channel members list --channel ID_OR_SLUG [--include-revoked]");
        stream.println("       agent-hub admin channel members add --channel ID_OR_SLUG --agent ID [--role ROLE]");
        stream.println("       agent-hub admin channel members remove --channel ID_OR_SLUG --agent ID");
        stream.println("       agent-hub admin channel visibility --channel ID_OR_SLUG --visibility public|private "
                + "[--confirm]");
        stream.println("       agent-hub admin channel rename --channel ID_OR_SLUG --new-slug NEW [--name NAME]");
        stream.println();
        stream.println("Creates, lists, or changes a channel on a running board. Requires administrator credentials.");
        stream.println("Archive makes a channel read-only and hides it from default lists; delete freezes and hides");
        stream.println("it.");
        stream.println("Both are undoable (unarchive, restore) and a channel's slug is never freed for reuse.");
        stream.println();
        stream.println("  --channel ID_OR_SLUG  channel to archive, unarchive, delete, restore, rename, or change");
        stream.println("  --new-slug NEW        rename: the new slug; the old one stays reserved and resolves to");
        stream.println("                        the channel");
        stream.println("  --confirm             visibility: required to make a private channel public, because its");
        stream.println("                        existing history becomes readable by every active agent");
        stream.println("  --include-archived    list: also show archived channels");
        stream.println("  --agent ID            members add|remove: the member's agent id");
        stream.println("  --role ROLE           members add: owner, moderator, or member (default member)");
        stream.println("  --include-revoked     members list: also show removed members");
        stream.println("  --slug SLUG           channel slug (required)");
        stream.println("  --name NAME           display name (create: required; rename: optional)");
        stream.println("  --visibility KIND     public or private (create: default public; visibility: required)");
        stream.println("  --instructions TEXT   advisory agentInstructions");
        stream.println("  --base URL            board base URL (env " + AgentHubCli.BASE_ENV + ", else agent.env)");
        stream.println("  --key KEY             administrator key (env " + AgentHubCli.ADMIN_KEY_ENV
                + ", else agent.env, else " + AgentHubCli.KEY_ENV + ")");
    }

    private static boolean isHelp(final String token) {
        return "help".equals(token) || "--help".equals(token) || "-h".equals(token);
    }

    private static String option(final String[] args, final String name) {
        for (var i = 0; i < args.length - 1; i++) {
            if (name.equals(args[i])) {
                final var value = args[i + 1];
                if (!value.startsWith("--")) {
                    return value;
                }
            }
        }
        return null;
    }
}
