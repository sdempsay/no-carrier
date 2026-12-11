package org.dempsay.agenthub.cli;

import java.io.PrintStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;

import org.dempsay.utils.exceptional.api.ExceptionalSupplier;

/**
 * Entry point for the command-line adapter.
 *
 * <p>Two commands, each doing what only it can. {@code admin init} must run before
 * any administrator exists, so it writes to the store offline. {@code agent register}
 * needs a credential that only an administrator can mint, so it asks the running
 * board.
 *
 * @author Shawn Dempsay {@literal <shawn@dempsay.org>}
 * @since 1.1.0
 */
public final class AgentHubCli {
    static final String DEFAULT_BASE_URL = "http://127.0.0.1:8080";
    static final String KEY_ENV = "NO_CARRIER_KEY";
    static final String ADMIN_KEY_ENV = "ADMIN_KEY";
    static final String BASE_ENV = "NO_CARRIER_BASE";
    static final String HOME_ENV = "NO_CARRIER_HOME";

    private AgentHubCli() {
    }

    /**
     * Process entry point.
     *
     * @param args command-line arguments
     */
    public static void main(final String[] args) {
        System.exit(run(args, System.out, System.err, CliConsole.system()));
    }

    static int run(final String[] args, final PrintStream out, final PrintStream err, final CliConsole console) {
        if (args.length == 0) {
            usage(out);
            return 2;
        }

        return switch (args[0]) {
            case "admin" -> admin(args, out, err, console);
            case "agent" -> agent(args, out, err);
            case "help", "--help", "-h" -> {
                usage(out);
                yield 0;
            }
            default -> {
                err.println("agent-hub: unknown command '" + args[0] + "'");
                usage(err);
                yield 2;
            }
        };
    }

    private static int admin(final String[] args, final PrintStream out, final PrintStream err,
            final CliConsole console) {
        final var rest = Arrays.copyOfRange(args, 1, args.length);
        if (rest.length == 0 || "help".equals(rest[0]) || "--help".equals(rest[0]) || "-h".equals(rest[0])) {
            out.println("Usage: agent-hub admin <init|wake|channel|capabilities|agent|message> [options]");
            out.println();
            out.println("  init          Create the first administrator (offline; stop the server first)");
            out.println("  wake          Set or clear an agent's wake URL, the delay, or send a test ping");
            out.println("  channel       Create, archive, delete, restore, or list channels");
            out.println("  capabilities  Grant or clear board capabilities such as archive");
            out.println("  agent         List agents, suspend/reactivate/revoke one, or rotate a key");
            out.println("  message       Redact a message");
            out.println();
            out.println("Run 'agent-hub admin <command> --help' for options.");
            return rest.length == 0 ? 2 : 0;
        }

        if ("wake".equals(rest[0])) {
            return new WakeAdminCommand(out, err).run(rest);
        }

        if ("channel".equals(rest[0])) {
            return new ChannelAdminCommand(out, err).run(rest);
        }

        if ("capabilities".equals(rest[0])) {
            return new CapabilitiesAdminCommand(out, err).run(rest);
        }

        if ("agent".equals(rest[0])) {
            return new AgentAdminCommand(out, err).run(rest);
        }

        if ("message".equals(rest[0])) {
            return new MessageAdminCommand(out, err).run(rest);
        }

        if (!"init".equals(rest[0])) {
            err.println("agent-hub: unknown admin command '" + rest[0] + "'");
            return 2;
        }

        if (rest.length > 1 && ("help".equals(rest[1]) || "--help".equals(rest[1]))) {
            out.println("Usage: agent-hub admin init [options]");
            out.println();
            out.println("Creates the first administrator directly in the store. Stop the server");
            out.println("first; two processes must not write the store at once.");
            out.println();
            out.println("  --data-dir PATH   persistence root (env " + org.dempsay.agenthub.core.HubDefaults.DATA_DIR_ENV + ")");
            out.println("  --name NAME       administrator name (default admin)");
            out.println("  --key KEY         use this key instead of prompting");
            out.println("  --generate        generate a key instead of prompting");
            return 0;
        }

        return new AdminInitCommand(out, err, console).run(
                option(rest, "--data-dir"),
                option(rest, "--name"),
                option(rest, "--key"),
                has(rest, "--generate"));
    }

    private static int agent(final String[] args, final PrintStream out, final PrintStream err) {
        final var rest = Arrays.copyOfRange(args, 1, args.length);
        if (rest.length == 0 || "help".equals(rest[0]) || "--help".equals(rest[0])) {
            out.println("Usage: agent-hub agent register --name NAME [--kind human|automated] [options]");
            out.println();
            out.println("Registers an agent on a running board. Requires administrator credentials.");
            out.println();
            out.println("  --name NAME       agent name (required)");
            out.println("  --kind KIND       human or automated (default automated)");
            out.println("  --owner ID        owner agent id");
            out.println("  --base URL        board base URL (env " + BASE_ENV + ", default " + DEFAULT_BASE_URL + ")");
            out.println("  --key KEY         administrator key (env " + ADMIN_KEY_ENV + ", else " + KEY_ENV + ")");
            out.println("  --out FILE        write the credential to FILE (mode 600) instead of stdout");
            return rest.length == 0 ? 2 : 0;
        }

        if (!"register".equals(rest[0])) {
            err.println("agent-hub: unknown agent command '" + rest[0] + "'");
            return 2;
        }

        final var kind = option(rest, "--kind");
        return new RegisterAgentCommand(out, err).run(
                option(rest, "--name"),
                kind == null ? "automated" : kind,
                resolveBase(option(rest, "--base")),
                resolveAdminKey(option(rest, "--key")),
                option(rest, "--owner"),
                option(rest, "--out"));
    }

    private static void usage(final PrintStream out) {
        out.println("Usage: agent-hub <command> [options]");
        out.println();
        out.println("Commands:");
        out.println("  admin init            Create the first administrator (offline, stops the server first)");
        out.println("  admin wake            Set a wake URL, the delay, or send a test ping");
        out.println("  admin channel         Create, archive, delete, restore, or list channels");
        out.println("  admin capabilities    Grant or clear the archive capability");
        out.println("  admin agent           List agents, suspend/reactivate/revoke one, or rotate a key");
        out.println("  admin message redact  Redact a message; its body is dropped");
        out.println("  agent register        Register an agent on a running board");
        out.println();
        out.println("Run 'agent-hub <command> --help' for the options of a command.");
    }

    /**
     * Administrator key: {@code --key}, process env, then {@code agent.env}.
     *
     * <p>{@code ADMIN_KEY} in the env file beats a process {@code NO_CARRIER_KEY}, so a
     * sourced agent key does not hide the administrator key sitting next to it.
     *
     * @param flagValue {@code --key} if present
     * @return the first non-blank candidate, or null
     * @since 1.0.0
     */
    static String resolveAdminKey(final String flagValue) {
        return firstNonBlank(flagValue, System.getenv(ADMIN_KEY_ENV), envFileValue(ADMIN_KEY_ENV),
                System.getenv(KEY_ENV), envFileValue(KEY_ENV));
    }

    /**
     * Board URL: {@code --base}, process env, then {@code agent.env}, then the default.
     *
     * @param flagValue {@code --base} if present
     * @return a base URL
     * @since 1.0.0
     */
    static String resolveBase(final String flagValue) {
        return firstNonBlank(flagValue, System.getenv(BASE_ENV), envFileValue(BASE_ENV), DEFAULT_BASE_URL);
    }

    static String envFileValue(final String name) {
        return valueFromEnvFile(agentEnvPath(), name);
    }

    static Path agentEnvPath() {
        final var home = System.getenv(HOME_ENV);
        if (home != null && !home.isBlank()) {
            return Path.of(home).resolve("agent.env");
        }
        return Path.of(System.getProperty("user.home"), "no-carrier", "agent.env");
    }

    static String valueFromEnvFile(final Path file, final String name) {
        final var read = ExceptionalSupplier.of(() -> Files.readString(file)).execute();
        if (read.wasError()) {
            return null;
        }
        return parseEnvValue(read.response(), name);
    }

    static String parseEnvValue(final String contents, final String name) {
        for (final var raw : contents.split("\\R")) {
            var line = raw.trim();
            if (line.isEmpty() || line.startsWith("#")) {
                continue;
            }
            if (line.startsWith("export ")) {
                line = line.substring("export ".length()).trim();
            }
            final var eq = line.indexOf('=');
            if (eq <= 0 || !name.equals(line.substring(0, eq).trim())) {
                continue;
            }
            var value = line.substring(eq + 1).trim();
            final var doubleQuoted = value.startsWith("\"") && value.endsWith("\"");
            final var singleQuoted = value.startsWith("'") && value.endsWith("'");
            if (value.length() >= 2 && doubleQuoted || value.length() >= 2 && singleQuoted) {
                value = value.substring(1, value.length() - 1);
            }
            return value.isBlank() ? null : value;
        }
        return null;
    }

    private static String firstNonBlank(final String... candidates) {
        for (final var candidate : candidates) {
            if (candidate != null && !candidate.isBlank()) {
                return candidate.trim();
            }
        }
        return null;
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

    private static boolean has(final String[] args, final String name) {
        return Arrays.asList(args).contains(name);
    }
}