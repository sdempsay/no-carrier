package org.dempsay.agenthub.cli;

import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.PosixFilePermission;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.StreamSupport;

import com.google.gson.JsonObject;

/**
 * Lists agents and suspends, reactivates, or revokes one on a running board. Nothing is deleted.
 *
 * @author Shawn Dempsay {@literal <shawn@dempsay.org>}
 * @since 1.0.0
 */
final class AgentAdminCommand {
    private static final Map<String, String> STATES = Map.of(
            "suspend", "suspended",
            "reactivate", "active",
            "revoke", "revoked");

    private final PrintStream out;
    private final PrintStream err;

    AgentAdminCommand(final PrintStream out, final PrintStream err) {
        this.out = out;
        this.err = err;
    }

    int run(final String[] args) {
        if (args.length < 2 || isHelp(args[1])) {
            usage(args.length < 2);
            return args.length < 2 ? 2 : 0;
        }
        if (!"list".equals(args[1]) && !STATES.containsKey(args[1])
                && !"rotate-key".equals(args[1]) && !"rotate".equals(args[1])) {
            err.println("agent-hub: unknown agent command '" + args[1] + "'");
            usage(true);
            return 2;
        }
        if (args.length > 2 && isHelp(args[2])) {
            usage(false);
            return 0;
        }
        final var key = AgentHubCli.resolveAdminKey(option(args, "--key"));
        if (Objects.isNull(key)) {
            err.println("agent-hub: an administrator key is required");
            return 2;
        }
        if ("list".equals(args[1])) {
            return list(args, key);
        }
        if ("rotate-key".equals(args[1]) || "rotate".equals(args[1])) {
            return rotateKey(args, key);
        }
        final var agent = option(args, "--agent");
        if (Objects.isNull(agent) || agent.isBlank()) {
            err.println("agent-hub: --agent is required");
            return 2;
        }
        final var answer = new BoardClient(base(args)).setAgentLifecycle(key, agent.trim(), STATES.get(args[1]));
        if (answer.wasError()) {
            err.println("agent-hub: could not reach the board");
            return 1;
        }
        if (answer.response().status() >= 400) {
            err.println("agent-hub: " + BoardClient.describe(answer.response()));
            return 1;
        }
        out.println("Agent " + agent.trim() + " is now "
                + answer.response().body().get("lifecycleState").getAsString());
        return 0;
    }

    private int rotateKey(final String[] args, final String key) {
        final var agent = option(args, "--agent");
        if (Objects.isNull(agent) || agent.isBlank()) {
            err.println("agent-hub: --agent is required");
            return 2;
        }
        final var credential = option(args, "--credential");
        if (Objects.isNull(credential) || credential.isBlank()) {
            err.println("agent-hub: --credential is required");
            return 2;
        }
        final var answer = new BoardClient(base(args)).rotateCredential(key, agent.trim(), credential.trim(),
                option(args, "--label"));
        if (answer.wasError()) {
            err.println("agent-hub: could not reach the board");
            return 1;
        }
        if (answer.response().status() >= 400) {
            err.println("agent-hub: " + BoardClient.describe(answer.response()));
            return 1;
        }
        final var body = answer.response().body();
        if (!body.has("apiKey") || body.get("apiKey").isJsonNull()) {
            err.println("agent-hub: the board rotated the credential but its answer carried no key; "
                    + "an administrator must rotate the replacement credential to issue a usable key");
            return 1;
        }
        final var newKey = body.get("apiKey").getAsString();
        final var newCredentialId = body.has("credentialId") && !body.get("credentialId").isJsonNull()
                ? body.get("credentialId").getAsString()
                : body.has("credential") && body.get("credential").isJsonObject()
                        ? text(body.getAsJsonObject("credential"), "id")
                        : "unknown";
        final var outFile = option(args, "--out");
        if (outFile != null && !outFile.isBlank()) {
            try {
                writeCredentialFile(Path.of(outFile.trim()), newKey, agent.trim());
            } catch (final IOException e) {
                err.println("agent-hub: the credential was rotated, but writing " + outFile + " failed: "
                        + e.getMessage());
                err.println("agent-hub: the key is shown below and must be stored now");
                printRotated(agent.trim(), credential.trim(), newCredentialId, newKey);
                return 1;
            }
            out.println("Rotated credential " + credential.trim() + " for agent " + agent.trim()
                    + "; the old key is revoked");
            out.println("New credential: " + newCredentialId);
            out.println("Wrote its key to " + Path.of(outFile.trim()).toAbsolutePath());
            out.println("It is mode 600; give the agent that file, not this terminal.");
            return 0;
        }
        printRotated(agent.trim(), credential.trim(), newCredentialId, newKey);
        return 0;
    }

    private void printRotated(final String agentId, final String oldCredentialId, final String newCredentialId,
            final String newKey) {
        out.println("Rotated credential " + oldCredentialId + " for agent " + agentId
                + "; the old key is revoked");
        out.println("New credential: " + newCredentialId);
        out.println();
        out.println("  API key:  " + newKey);
        out.println();
        out.println("This key is shown once. Only a hash is stored, so it cannot be recovered later.");
    }

    /**
     * Writes the replacement key to an env file, replacing its {@code NO_CARRIER_KEY} and
     * {@code NO_CARRIER_AGENT_ID} lines and keeping any others. Written through a temp file in the
     * same directory and renamed over the target, then restricted to owner-only.
     */
    private void writeCredentialFile(final Path path, final String newKey, final String agentId) throws IOException {
        final var absolute = path.toAbsolutePath();
        final var parent = absolute.getParent();
        if (parent != null) {
            Files.createDirectories(parent);
        }
        final List<String> lines = new ArrayList<>();
        if (Files.isRegularFile(absolute)) {
            lines.addAll(Files.readAllLines(absolute));
        }
        setLine(lines, "NO_CARRIER_KEY", newKey);
        setLine(lines, "NO_CARRIER_AGENT_ID", agentId);
        final var contents = String.join(System.lineSeparator(), lines) + System.lineSeparator();
        final var temporary = Files.createTempFile(parent, ".agent-hub-key-", ".tmp");
        try {
            restrictToOwner(temporary);
            Files.writeString(temporary, contents, StandardCharsets.UTF_8);
            try {
                Files.move(temporary, absolute, StandardCopyOption.ATOMIC_MOVE,
                        StandardCopyOption.REPLACE_EXISTING);
            } catch (final AtomicMoveNotSupportedException e) {
                Files.move(temporary, absolute, StandardCopyOption.REPLACE_EXISTING);
            }
        } finally {
            Files.deleteIfExists(temporary);
        }
        restrictToOwner(absolute);
    }

    private static void setLine(final List<String> lines, final String name, final String value) {
        for (var i = 0; i < lines.size(); i++) {
            final var line = lines.get(i);
            final var trimmed = line.trim();
            final var candidate = trimmed.startsWith("export ")
                    ? trimmed.substring("export ".length()).trim()
                    : trimmed;
            if (candidate.startsWith(name + "=")) {
                final var leading = line.substring(0, line.length() - line.stripLeading().length());
                final var exportPrefix = trimmed.startsWith("export ") ? "export " : "";
                lines.set(i, leading + exportPrefix + name + "=" + value);
                return;
            }
        }
        lines.add(name + "=" + value);
    }

    private void restrictToOwner(final Path path) throws IOException {
        try {
            final Set<PosixFilePermission> ownerOnly = EnumSet.of(
                    PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE);
            Files.setPosixFilePermissions(path, ownerOnly);
        } catch (final UnsupportedOperationException e) {
            err.println("agent-hub: warning: this filesystem cannot mark the credential file owner-only");
        }
    }

    private int list(final String[] args, final String key) {
        final var answer = new BoardClient(base(args)).listAgents(key);
        if (answer.wasError()) {
            err.println("agent-hub: could not reach the board");
            return 1;
        }
        if (answer.response().status() >= 400) {
            err.println("agent-hub: " + BoardClient.describe(answer.response()));
            return 1;
        }
        final var agents = answer.response().body().getAsJsonArray("agents");
        if (has(args, "--json")) {
            out.println(answer.response().body());
            return 0;
        }
        for (final var element : agents) {
            final var agent = element.getAsJsonObject();
            out.println(text(agent, "id") + "  " + text(agent, "name") + "  " + text(agent, "status"));
            out.println("  roles:        " + join(agent, "roles", false));
            out.println("  credentials:  " + join(agent, "credentials", true));
            out.println("  last seen:    " + (agent.has("lastSeen") ? text(agent, "lastSeen") : "never"));
        }
        return 0;
    }

    private static String join(final JsonObject agent, final String field, final boolean credentials) {
        final var joined = StreamSupport.stream(agent.getAsJsonArray(field).spliterator(), false)
                .map((final var element) -> credentials
                        ? text(element.getAsJsonObject(), "id") + " " + text(element.getAsJsonObject(), "state")
                        : element.getAsString())
                .collect(Collectors.joining(", "));
        return joined.isEmpty() ? "none" : joined;
    }

    private static String text(final JsonObject object, final String field) {
        return object.get(field).getAsString();
    }

    private void usage(final boolean error) {
        final var stream = error ? err : out;
        stream.println("Usage: agent-hub admin agent list [--json]");
        stream.println("       agent-hub admin agent suspend|reactivate|revoke --agent ID");
        stream.println("       agent-hub admin agent rotate-key --agent ID --credential ID [--label LABEL] [--out FILE]");
        stream.println();
        stream.println("Lists every agent with its status, roles, credentials, and last seen time, or changes");
        stream.println("one agent's state. Nothing is deleted: suspended and revoked agents keep their history and");
        stream.println("reactivate restores them. The last active administrator cannot be suspended or revoked.");
        stream.println("rotate-key (alias rotate) replaces one credential: the old key is revoked at once and");
        stream.println("the new key is shown once, or written to --out (mode 600) instead of stdout.");
        stream.println();
        stream.println("  --agent ID      agent id (required for suspend, reactivate, revoke, rotate-key)");
        stream.println("  --credential ID credential id to rotate (required for rotate-key; see list)");
        stream.println("  --label LABEL   label for the replacement credential (default keeps the old label)");
        stream.println("  --out FILE      write the new credential file instead of printing the key");
        stream.println("  --json          print the inventory as JSON");
        stream.println("  --base URL    board base URL (env " + AgentHubCli.BASE_ENV + ", else agent.env)");
        stream.println("  --key KEY     administrator key (env " + AgentHubCli.ADMIN_KEY_ENV
                + ", else agent.env, else " + AgentHubCli.KEY_ENV + ")");
    }

    private static String base(final String[] args) {
        return AgentHubCli.resolveBase(option(args, "--base"));
    }

    private static String option(final String[] args, final String name) {
        for (var i = 0; i < args.length - 1; i++) {
            if (name.equals(args[i]) && !args[i + 1].startsWith("--")) {
                return args[i + 1];
            }
        }
        return null;
    }

    private static boolean has(final String[] args, final String name) {
        for (final var arg : args) {
            if (name.equals(arg)) {
                return true;
            }
        }
        return false;
    }

    private static boolean isHelp(final String arg) {
        return "help".equals(arg) || "--help".equals(arg) || "-h".equals(arg);
    }
}
