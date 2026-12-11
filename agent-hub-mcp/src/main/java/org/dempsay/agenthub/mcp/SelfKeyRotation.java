package org.dempsay.agenthub.mcp;

import java.io.IOException;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.PosixFilePermission;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.Set;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Rotates this connector's own key without ever exposing the replacement to the model.
 *
 * <p>An MCP tool result lands in the model context and transcripts, so returning the new key would
 * expose it. Instead this class calls the board's self-service rotation route, swaps the key in
 * memory so the next call uses it with no restart, atomically rewrites the env file the connector was
 * launched from, and returns only non-secret metadata.
 *
 * <p>That last step is why the key source matters. When the key came from a plain environment variable
 * or a client JSON config this process cannot rewrite, rotating would leave the connector presenting
 * a revoked key after its next restart, so the rotation is refused before anything is sent. When the
 * file write fails after the board has rotated, the replacement key stays in memory for this process,
 * the result reports the failure without the key, and it names the recovery path: an administrator
 * re-issues a key for this agent.
 */
final class SelfKeyRotation {

    private static final Logger LOG = LoggerFactory.getLogger(SelfKeyRotation.class);

    static final String KEY_FILE_ENV = "NO_CARRIER_KEY_FILE";
    static final String KEY_NAME = "NO_CARRIER_KEY";

    private final BoardClient client;
    private final Path keyFile;
    private final KeyFileRewriter rewriter;

    SelfKeyRotation(final BoardClient client, final Path keyFile) {
        this(client, keyFile, SelfKeyRotation::rewriteKeyFile);
    }

    SelfKeyRotation(final BoardClient client, final Path keyFile, final KeyFileRewriter rewriter) {
        this.client = client;
        this.keyFile = keyFile;
        this.rewriter = rewriter;
    }

    /**
     * Replaces the key line in an env file. The production implementation rewrites the file atomically;
     * tests inject a failing one to exercise the write-failure path deterministically.
     */
    @FunctionalInterface
    interface KeyFileRewriter {
        /**
         * @param file env file to rewrite
         * @param newKey replacement plaintext key; written to the file and nowhere else
         * @throws IOException if the file cannot be replaced
         */
        void rewrite(Path file, String newKey) throws IOException;
    }

    /**
     * Reads {@code NO_CARRIER_KEY} from an env file, so a connector launched with only
     * {@code NO_CARRIER_KEY_FILE} set still has a credential to present.
     *
     * @param file env file to read
     * @return the key the file assigns, or null when the file cannot be read or assigns none
     */
    static String keyFromFile(final Path file) {
        if (file == null) {
            return null;
        }
        final List<String> lines;
        try {
            lines = Files.readAllLines(file);
        } catch (final IOException e) {
            return null;
        }
        for (final var line : lines) {
            if (keyLinePrefix(line) != null) {
                var value = line.substring(line.indexOf('=') + 1).trim();
                if (value.length() >= 2 && value.startsWith("\"") && value.endsWith("\"")) {
                    value = value.substring(1, value.length() - 1);
                }
                return value.isBlank() ? null : value;
            }
        }
        return null;
    }

    /**
     * Rotates the connector's own credential, if its key source can be updated.
     *
     * <p>Serialized so two concurrent calls cannot interleave the in-memory swap and the file rewrite
     * and leave the file holding a key the board has already revoked.
     *
     * @return non-secret metadata: {@code rotated}, the new {@code credentialId} and {@code rotatedAt}
     *     on success, whether the env file was updated ({@code persisted}), or a refusal with a code
     *     and an explanation. Never contains a key, old or new
     * @throws IOException if the board cannot be reached before any rotation happens
     */
    synchronized JsonObject rotate() throws IOException {
        final var refusal = refusal();
        if (refusal != null) {
            return refusal;
        }
        final var answer = client.rotateMyKey();
        if (answer == null || !answer.isJsonObject()) {
            throw new IOException("the board's rotation answer was not an object");
        }
        final var body = answer.getAsJsonObject();
        if (body.has("code")) {
            // A board refusal (for example the credential is not active) rotated nothing, so the key
            // this connector holds is still the live one. Hand the board's own error back as-is.
            body.remove("apiKey");
            return body;
        }
        final var newKey = text(body, "apiKey");
        if (newKey == null || newKey.isBlank()) {
            throw new IOException("the board rotated without returning a key");
        }
        final var credentialId = credentialId(body);
        final var rotatedAt = rotatedAt(body);
        final var agentId = text(body, "agentId");
        // Swap first: from here on the old key is dead at the board, so this process must present the
        // replacement even if the file rewrite below fails.
        client.replaceKey(newKey);
        final var result = new JsonObject();
        result.addProperty("rotated", true);
        if (agentId != null && !agentId.isBlank()) {
            result.addProperty("agentId", agentId);
        }
        if (credentialId != null && !credentialId.isBlank()) {
            result.addProperty("credentialId", credentialId);
        }
        if (rotatedAt != null && !rotatedAt.isBlank()) {
            result.addProperty("rotatedAt", rotatedAt);
        }
        try {
            rewriter.rewrite(keyFile, newKey);
            result.addProperty("persisted", true);
        } catch (final IOException e) {
            LOG.warn("rotated this connector's key but could not rewrite {}: {}", keyFile, e.getMessage());
            result.addProperty("persisted", false);
            result.addProperty("code", "KEY_FILE_WRITE_FAILED");
            result.addProperty("message", "The board rotated this connector's key and this process is "
                    + "now using the new key in memory, but the new key could not be written to "
                    + keyFile + " (" + describe(e) + "). The new key is not shown here. If this "
                    + "connector restarts before that file holds the new key, it will present the "
                    + "revoked old key and fail. Recovery: an administrator can rotate this agent's "
                    + "credential again (POST /api/v1/agents/{agent}/credentials/{credential}/rotate, "
                    + "or agent-hub admin agent rotate-key) and hand out the replacement, or update "
                    + "the env file by hand from a key an administrator issues.");
        }
        return result;
    }

    /**
     * Checks, before anything is sent to the board, whether the key this connector runs with can be
     * replaced in its source file.
     *
     * @return a refusal object naming the problem, or null when rotation may proceed
     */
    private JsonObject refusal() {
        if (keyFile == null) {
            return refuse("KEY_SOURCE_NOT_WRITABLE", "This connector's key did not come from a file it "
                    + "can rewrite, so rotating would strand it on a revoked key at its next restart. "
                    + "Relaunch the connector with " + KEY_FILE_ENV + " pointing at the env file that "
                    + "holds " + KEY_NAME + " (for example bob.env, mode 600), then call rotate_my_key "
                    + "again. A plain " + KEY_NAME + " environment variable and a client JSON config "
                    + "cannot be updated by this connector, so no rotation was sent to the board.");
        }
        final var problems = new ArrayList<String>();
        if (!Files.isRegularFile(keyFile)) {
            problems.add(keyFile + " is not a regular file");
        } else {
            if (!Files.isWritable(keyFile)) {
                problems.add(keyFile + " is not writable");
            }
            final var parent = keyFile.toAbsolutePath().getParent();
            if (parent == null || !Files.isWritable(parent)) {
                problems.add("the directory holding " + keyFile + " is not writable, so the file "
                        + "cannot be replaced atomically");
            }
            if (problems.isEmpty()) {
                final var fileKey = keyFromFile(keyFile);
                if (fileKey == null) {
                    problems.add(keyFile + " holds no " + KEY_NAME + " line to replace");
                } else if (!client.presentsKey(fileKey)) {
                    problems.add(keyFile + " holds a " + KEY_NAME + " this connector is not presenting, "
                            + "so it is not the file this connector was launched from");
                }
            }
        }
        if (problems.isEmpty()) {
            return null;
        }
        return refuse("KEY_SOURCE_NOT_WRITABLE", "No rotation was sent to the board: " + String.join("; ", problems)
                + ". Relaunch this connector with " + KEY_FILE_ENV + " pointing at a writable env file "
                + "that holds " + KEY_NAME + ", or ask an administrator to rotate this agent's key.");
    }

    /**
     * Atomically replaces the {@code NO_CARRIER_KEY} line: the new contents go to a temp file in the
     * same directory, carrying the original file's permissions, and are renamed over the env file.
     *
     * @param file env file to rewrite
     * @param newKey the replacement plaintext key; written to the file and nowhere else
     * @throws IOException if the env file cannot be read or replaced
     */
    private static void rewriteKeyFile(final Path file, final String newKey) throws IOException {
        final var keyFile = file;
        final var absolute = keyFile.toAbsolutePath();
        final var directory = absolute.getParent();
        final var permissions = permissionsOf(keyFile);
        final var contents = String.join(System.lineSeparator(),
                replacedLines(Files.readAllLines(keyFile), newKey)) + System.lineSeparator();
        final var temporary = Files.createTempFile(directory, ".no-carrier-key-", ".tmp");
        try {
            applyPermissions(temporary, permissions);
            Files.writeString(temporary, contents);
            try {
                Files.move(temporary, absolute, StandardCopyOption.ATOMIC_MOVE,
                        StandardCopyOption.REPLACE_EXISTING);
            } catch (final AtomicMoveNotSupportedException e) {
                Files.move(temporary, absolute, StandardCopyOption.REPLACE_EXISTING);
            }
        } finally {
            Files.deleteIfExists(temporary);
        }
    }

    private static List<String> replacedLines(final List<String> lines, final String newKey) {
        final var replaced = new ArrayList<String>();
        var done = false;
        for (final var line : lines) {
            final var prefix = keyLinePrefix(line);
            if (prefix != null && !done) {
                final var quote = isQuoted(line) ? "\"" : "";
                replaced.add(prefix + quote + newKey + quote);
                done = true;
            } else {
                replaced.add(line);
            }
        }
        if (!done) {
            replaced.add(KEY_NAME + "=" + newKey);
        }
        return replaced;
    }

    private static boolean isQuoted(final String line) {
        final var value = line.substring(line.indexOf('=') + 1).trim();
        return value.length() >= 2 && value.startsWith("\"") && value.endsWith("\"");
    }

    /**
     * @param line one env-file line
     * @return everything up to and including {@code =} when the line assigns {@code NO_CARRIER_KEY},
     *     preserving a leading {@code export }; otherwise null
     */
    private static String keyLinePrefix(final String line) {
        final var trimmed = line.stripLeading();
        final var candidate = trimmed.startsWith("export ") ? trimmed.substring("export ".length()).stripLeading()
                : trimmed;
        final var eq = candidate.indexOf('=');
        if (eq <= 0 || !KEY_NAME.equals(candidate.substring(0, eq).trim())) {
            return null;
        }
        final var leading = line.substring(0, line.length() - trimmed.length());
        final var exportPrefix = trimmed.startsWith("export ") ? "export " : "";
        return leading + exportPrefix + KEY_NAME + "=";
    }

    private static Set<PosixFilePermission> permissionsOf(final Path file) {
        try {
            return Files.getPosixFilePermissions(file);
        } catch (final IOException | UnsupportedOperationException e) {
            return EnumSet.of(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE);
        }
    }

    private static void applyPermissions(final Path file, final Set<PosixFilePermission> permissions)
            throws IOException {
        try {
            Files.setPosixFilePermissions(file, permissions);
        } catch (final UnsupportedOperationException e) {
            LOG.warn("this filesystem cannot preserve the env file permissions on {}", file);
        }
    }

    private static JsonObject refuse(final String code, final String message) {
        final var refusal = new JsonObject();
        refusal.addProperty("rotated", false);
        refusal.addProperty("code", code);
        refusal.addProperty("message", message);
        return refusal;
    }

    private static String describe(final IOException e) {
        final var message = e.getMessage();
        return message == null || message.isBlank() ? e.getClass().getSimpleName() : message;
    }

    private static String credentialId(final JsonObject body) {
        final var flat = text(body, "credentialId");
        if (flat != null && !flat.isBlank()) {
            return flat;
        }
        final var nested = body.get("credential");
        return nested != null && nested.isJsonObject() ? text(nested.getAsJsonObject(), "id") : null;
    }

    private static String rotatedAt(final JsonObject body) {
        final var flat = text(body, "rotatedAt");
        if (flat != null && !flat.isBlank()) {
            return flat;
        }
        final var created = text(body, "createdAt");
        if (created != null && !created.isBlank()) {
            return created;
        }
        final var nested = body.get("credential");
        return nested != null && nested.isJsonObject() ? text(nested.getAsJsonObject(), "createdAt") : null;
    }

    private static String text(final JsonObject body, final String field) {
        final JsonElement value;
        try {
            value = body.get(field);
            return value == null || value.isJsonNull() ? null : value.getAsString();
        } catch (final IllegalStateException | ClassCastException | UnsupportedOperationException e) {
            return null;
        }
    }
}
