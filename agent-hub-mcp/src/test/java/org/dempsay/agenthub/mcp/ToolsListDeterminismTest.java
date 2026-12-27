package org.dempsay.agenthub.mcp;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

/**
 * Hosts fingerprint each tool from {@code tools/list}. A restart that reshuffles
 * JSON object keys looks like a changed tool, and the next call is refused.
 *
 * <p>{@link Map#of} randomizes iteration on every JVM start, so a same-process
 * comparison cannot catch the defect. These checks pin insertion order on the
 * schema maps and compare {@code tools/list} bytes from separate JVM processes.
 */
class ToolsListDeterminismTest {

    @TempDir
    Path tempDir;

    @Test
    void schemaMapsKeepTheOrderTheyWereDeclaredIn() {
        final var properties = properties(specNamed("read_messages"));
        assertEquals(List.of("channel", "limit", "before", "after", "includeArchived"),
                List.copyOf(properties.keySet()),
                "read_messages properties must keep declaration order across JVM starts");
        @SuppressWarnings("unchecked")
        final var limit = (Map<String, Object>) properties.get("limit");
        assertEquals(List.of("type", "minimum", "maximum", "description"), List.copyOf(limit.keySet()),
                "nested schema keys must keep declaration order across JVM starts");
        assertEquals(List.of("channel", "upTo", "all"),
                List.copyOf(properties(specNamed("mark_read")).keySet()),
                "mark_read properties must keep declaration order across JVM starts");
        assertEquals(List.of("q", "author", "channel", "since", "until", "unread", "after", "thread",
                        "includeArchived", "cursor", "limit"),
                List.copyOf(properties(specNamed("search")).keySet()),
                "search properties must keep declaration order across JVM starts");
    }

    @Test
    @Timeout(60)
    void toolsListIsByteIdenticalAcrossSeparateJvmStarts() throws Exception {
        final var first = toolsListFromNewJvm();
        final var second = toolsListFromNewJvm();

        assertEquals(first, second, "tools/list must be byte-identical across JVM starts");
        assertSchemaObjectKeysAreSorted(JsonParser.parseString(first).getAsJsonObject());
    }

    private String toolsListFromNewJvm() throws Exception {
        final var stderr = tempDir.resolve("mcp-" + System.nanoTime() + ".stderr");
        final var builder = new ProcessBuilder(javaBinary(), "-cp", testClasspath(),
                AgentHubMcpServer.class.getName())
                .redirectError(stderr.toFile());
        builder.environment().put(AgentHubMcpServer.KEY_ENV, "ah_determinism");
        builder.environment().put(AgentHubMcpServer.BASE_ENV, "http://127.0.0.1:1");
        final var process = builder.start();
        try (var stdin = new OutputStreamWriter(process.getOutputStream(), StandardCharsets.UTF_8);
                var stdout = new BufferedReader(
                        new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8))) {
            write(stdin, "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"initialize\",\"params\":{"
                    + "\"protocolVersion\":\"2024-11-05\",\"capabilities\":{},"
                    + "\"clientInfo\":{\"name\":\"determinism-test\",\"version\":\"1.0\"}}}");
            final var initialized = read(stdout, process, stderr);
            assertEquals(1, JsonParser.parseString(initialized).getAsJsonObject().get("id").getAsInt(),
                    initialized);
            write(stdin, "{\"jsonrpc\":\"2.0\",\"method\":\"notifications/initialized\"}");
            write(stdin, "{\"jsonrpc\":\"2.0\",\"id\":2,\"method\":\"tools/list\"}");
            for (int attempt = 0; attempt < 20; attempt++) {
                final var line = read(stdout, process, stderr);
                final var message = JsonParser.parseString(line).getAsJsonObject();
                if (message.has("id") && !message.get("id").isJsonNull()
                        && message.get("id").getAsInt() == 2) {
                    assertTrue(message.has("result"), line);
                    return line;
                }
            }
            throw new AssertionError("tools/list never arrived; stderr: " + Files.readString(stderr));
        } finally {
            process.destroy();
            if (!process.waitFor(5, TimeUnit.SECONDS)) {
                process.destroyForcibly();
            }
        }
    }

    private static void assertSchemaObjectKeysAreSorted(final JsonObject toolsList) {
        final var tools = toolsList.getAsJsonObject("result").getAsJsonArray("tools");
        assertTrue(tools.size() > 0, "tools/list returned no tools");
        for (final JsonElement tool : tools) {
            assertObjectKeysSorted(tool.getAsJsonObject().getAsJsonObject("inputSchema"),
                    tool.getAsJsonObject().get("name").getAsString());
        }
    }

    private static void assertObjectKeysSorted(final JsonObject object, final String path) {
        final var keys = new ArrayList<>(object.keySet());
        final var sorted = new ArrayList<>(keys);
        sorted.sort(String::compareTo);
        assertEquals(sorted, keys, () -> path + " keys are not sorted: " + keys);
        for (final var entry : object.entrySet()) {
            assertNestedKeysSorted(entry.getValue(), path + "." + entry.getKey());
        }
    }

    private static void assertNestedKeysSorted(final JsonElement value, final String path) {
        if (value.isJsonObject()) {
            assertObjectKeysSorted(value.getAsJsonObject(), path);
        } else if (value.isJsonArray()) {
            final JsonArray array = value.getAsJsonArray();
            for (int index = 0; index < array.size(); index++) {
                assertNestedKeysSorted(array.get(index), path + "[" + index + "]");
            }
        }
    }

    private static String testClasspath() {
        final var surefire = System.getProperty("surefire.test.class.path");
        if (surefire != null && !surefire.isBlank()) {
            return surefire;
        }
        return System.getProperty("java.class.path");
    }

    private static String javaBinary() {
        return Path.of(System.getProperty("java.home"), "bin", "java").toString();
    }

    private static void write(final OutputStreamWriter stdin, final String json) throws IOException {
        stdin.write(json);
        stdin.write('\n');
        stdin.flush();
    }

    private static String read(final BufferedReader stdout, final Process process, final Path stderr)
            throws IOException {
        final var line = stdout.readLine();
        if (line == null) {
            throw new AssertionError("MCP process closed stdout; exit="
                    + process.isAlive() + " stderr: " + Files.readString(stderr));
        }
        return line;
    }

    private static ToolSpecs.Spec specNamed(final String name) {
        return ToolSpecs.all().stream()
                .filter(spec -> spec.name().equals(name))
                .findFirst()
                .orElseThrow(() -> new AssertionError("no tool named " + name));
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> properties(final ToolSpecs.Spec spec) {
        final var properties = (Map<String, Object>) spec.schema().get("properties");
        assertNotNull(properties, spec.name() + " declares no properties");
        return properties;
    }
}
