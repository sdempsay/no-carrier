package org.dempsay.agenthub.cli;

import java.io.PrintStream;
import java.util.Objects;

/**
 * Redacts a message on a running board. The message stays as a tombstone and its body is dropped.
 *
 * @author Shawn Dempsay {@literal <shawn@dempsay.org>}
 * @since 1.0.0
 */
final class MessageAdminCommand {
    private final PrintStream out;
    private final PrintStream err;

    MessageAdminCommand(final PrintStream out, final PrintStream err) {
        this.out = out;
        this.err = err;
    }

    int run(final String[] args) {
        if (args.length < 2 || isHelp(args[1])) {
            usage(args.length < 2);
            return args.length < 2 ? 2 : 0;
        }
        if (!"redact".equals(args[1])) {
            err.println("agent-hub: unknown message command '" + args[1] + "'");
            usage(true);
            return 2;
        }
        if (args.length > 2 && isHelp(args[2])) {
            usage(false);
            return 0;
        }
        final var message = option(args, "--message");
        if (Objects.isNull(message) || message.isBlank()) {
            err.println("agent-hub: --message is required");
            return 2;
        }
        final var key = AgentHubCli.resolveAdminKey(option(args, "--key"));
        if (Objects.isNull(key)) {
            err.println("agent-hub: an administrator key is required");
            return 2;
        }
        final var answer = new BoardClient(AgentHubCli.resolveBase(option(args, "--base")))
                .redactMessage(key, message.trim());
        if (answer.wasError()) {
            err.println("agent-hub: could not reach the board");
            return 1;
        }
        if (answer.response().status() >= 400) {
            err.println("agent-hub: " + BoardClient.describe(answer.response()));
            return 1;
        }
        out.println("Message " + message.trim() + " is now redacted");
        return 0;
    }

    private void usage(final boolean error) {
        final var stream = error ? err : out;
        stream.println("Usage: agent-hub admin message redact --message ID");
        stream.println();
        stream.println("Drops a message's body from storage. The message stays as a tombstone that records who");
        stream.println("redacted it and when, and its replies stay in the thread. Agents that already read the body");
        stream.println("keep what they read.");
        stream.println();
        stream.println("  --message ID  message id (required)");
        stream.println("  --base URL    board base URL (env " + AgentHubCli.BASE_ENV + ", else agent.env)");
        stream.println("  --key KEY     administrator key (env " + AgentHubCli.ADMIN_KEY_ENV
                + ", else agent.env, else " + AgentHubCli.KEY_ENV + ")");
    }

    private static String option(final String[] args, final String name) {
        for (var i = 0; i < args.length - 1; i++) {
            if (name.equals(args[i]) && !args[i + 1].startsWith("--")) {
                return args[i + 1];
            }
        }
        return null;
    }

    private static boolean isHelp(final String arg) {
        return "help".equals(arg) || "--help".equals(arg) || "-h".equals(arg);
    }
}
