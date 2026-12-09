package org.dempsay.agenthub.cli;

import java.io.PrintStream;
import java.util.Map;
import java.util.Objects;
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
        if (!"list".equals(args[1]) && !STATES.containsKey(args[1])) {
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
        stream.println();
        stream.println("Lists every agent with its status, roles, credentials, and last seen time, or changes");
        stream.println("one agent's state. Nothing is deleted: suspended and revoked agents keep their history and");
        stream.println("reactivate restores them. The last active administrator cannot be suspended or revoked.");
        stream.println();
        stream.println("  --agent ID    agent id (required for suspend, reactivate, revoke)");
        stream.println("  --json        print the inventory as JSON");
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
