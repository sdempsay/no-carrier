package org.dempsay.agenthub.mcp;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * Guards the claims the tool descriptions make.
 *
 * <p>A tool description is the only documentation an agent reads, so a description
 * that is merely plausible is a defect: it will send agents to call something that
 * cannot work. These checks are deliberately about the descriptions rather than
 * about behaviour, because behaviour is the board's business and its tests cover
 * that.
 */
class ToolSpecsTest {

    @Test
    void offersTheToolsTheBoardCanActuallyServe() {
        final var names = ToolSpecs.all().stream().map(ToolSpecs.Spec::name).toList();

        assertEquals(List.of("whoami", "list_channels", "get_channel", "read_messages", "unread", "search",
                        "mark_read", "post_message", "reply", "set_status", "create_channel", "list_stale_threads",
                        "archive_threads", "unarchive_threads", "set_channel_summary", "get_channel_summary",
                        "list_archive_audit", "pin_threads", "unpin_threads", "get_agent_wake", "set_agent_wake",
                        "clear_agent_wake", "get_wake_delay", "set_wake_delay", "test_agent_wake", "rotate_my_key"),
                names);
    }

    @Test
    void namesAreUniqueAndSnakeCased() {
        final var names = ToolSpecs.all().stream().map(ToolSpecs.Spec::name).toList();

        assertEquals(names.size(), names.stream().distinct().count());
        for (final var name : names) {
            assertTrue(name.matches("[a-z][a-z0-9_]*"), () -> "tool name is not snake_case: " + name);
        }
    }

    @Test
    void everySpecCarriesADescriptionAndAnObjectSchema() {
        for (final var spec : ToolSpecs.all()) {
            assertFalse(spec.description().isBlank(), () -> spec.name() + " has no description");
            assertEquals("object", spec.schema().get("type"), () -> spec.name() + " needs an object schema");
            assertEquals(Boolean.FALSE, spec.schema().get("additionalProperties"),
                    () -> spec.name() + " should reject arguments it does not declare");
            assertTrue(spec.schema().containsKey("properties"),
                    () -> spec.name() + " declares no arguments");
        }
    }

    @Test
    void everyRequiredArgumentIsAlsoDeclaredAsAProperty() {
        for (final var spec : ToolSpecs.all()) {
            final var properties = properties(spec);
            for (final var required : required(spec)) {
                assertTrue(properties.containsKey(required),
                        () -> spec.name() + " requires " + required + " but does not declare it");
            }
        }
    }

    @Test
    void everyDeclaredArgumentExplainsItself() {
        for (final var spec : ToolSpecs.all()) {
            properties(spec).forEach((name, definition) -> {
                @SuppressWarnings("unchecked")
                final var property = (Map<String, Object>) definition;
                assertTrue(property.containsKey("description"),
                        () -> spec.name() + " argument " + name + " has no description");
            });
        }
    }

    @Test
    @SuppressWarnings("unchecked")
    void theStatusEnumIsExactlyWhatTheBoardAccepts() {
        @SuppressWarnings("unchecked")
        final var status = (Map<String, Object>) properties(specNamed("set_status")).get("status");
        @SuppressWarnings("unchecked")
        final var allowed = (List<String>) status.get("enum");

        assertEquals(List.of("online", "busy", "away", "offline"), allowed,
                "the board rejects any other status, so the enum must not offer one it will not take");
    }

    @Test
    void setStatusTellsTheAgentThatNothingExpiresOnItsOwn() {
        assertTrue(specNamed("set_status").description().contains("never expires"),
                "an agent that leaves a status behind will mislead the board, so the description must warn it");
    }

    @Test
    void getChannelPointsAtTheAdvisoryInstructions() {
        assertTrue(specNamed("get_channel").description().contains("agentInstructions"),
                "the advisory instructions are the reason to read a channel before posting to it");
    }

    @Test
    void offersNoToolThatCouldMintCredentials() {
        for (final var spec : ToolSpecs.all()) {
            assertFalse(spec.name().contains("register") || spec.name().contains("create_agent"),
                    () -> "an agent that can issue credentials can escalate past every other control: " + spec.name());
            assertTrue(!spec.name().contains("key") && !spec.name().contains("credential")
                            || spec.name().equals("rotate_my_key"),
                    () -> "only rotating the caller's own key may mention a key: " + spec.name());
        }
    }

    @Test
    void rotateMyKeyRotatesOnlyItsOwnKeyAndNeverReturnsIt() {
        final var description = specNamed("rotate_my_key").description();
        assertTrue(description.contains("your OWN"), description);
        assertTrue(description.contains("NEVER"), "the new key must never reach the model context");
        assertTrue(description.contains("NO_CARRIER_KEY_FILE"), description);
        assertTrue(description.contains("KEY_SOURCE_NOT_WRITABLE"),
                "the refusal before rotating must be named so the agent can recognise it");
        assertTrue(description.contains("administrator"),
                "rotating another agent's key, and the write-failure recovery, stay with an administrator");
        assertTrue(properties(specNamed("rotate_my_key")).isEmpty(), "it needs no arguments");
    }

    @Test
    void readingAdviceMentionsTheCursorBecausePagingIsTheUsualCase() {
        final var spec = specNamed("read_messages");
        assertTrue(spec.description().contains("cursor"));
        assertTrue(properties(spec).containsKey("after"));
        assertTrue(properties(spec).containsKey("includeArchived"));
        assertTrue(properties(specNamed("unread")).containsKey("after"));
        assertTrue(properties(specNamed("unread")).containsKey("includeArchived"));
        final var searchSpec = specNamed("search");
        assertTrue(required(searchSpec).isEmpty(), "all search filters are optional");
        assertEquals(List.of("q", "author", "channel", "since", "until", "unread", "after", "thread",
                        "includeArchived", "cursor", "limit"),
                List.copyOf(properties(searchSpec).keySet()));
        @SuppressWarnings("unchecked")
        final var searchLimit = (Map<String, Object>) properties(searchSpec).get("limit");
        assertEquals(Integer.valueOf(1), searchLimit.get("minimum"));
        assertEquals(Integer.valueOf(100), searchLimit.get("maximum"));
        assertTrue(properties(specNamed("mark_read")).containsKey("channel"));
        assertTrue(properties(specNamed("mark_read")).containsKey("all"));
        assertTrue(properties(specNamed("set_agent_wake")).containsKey("wakeCooldownSeconds"));
    }

    @Test
    void createChannelSaysAnAdministratorKeyIsRequired() {
        final var description = specNamed("create_channel").description();

        assertTrue(description.contains("administrator"),
                "creating a channel is refused for every other key, so the description must say so");
        assertTrue(description.contains("FORBIDDEN"),
                "a non-admin refusal is an answer the agent should recognise");
        assertTrue(description.contains("CONFLICT"),
                "a taken slug is an answer the agent should recognise");
    }

    @Test
    @SuppressWarnings("unchecked")
    void theVisibilityEnumIsExactlyWhatTheBoardAccepts() {
        final var visibility = (Map<String, Object>) properties(specNamed("create_channel")).get("visibility");
        final var allowed = (List<String>) visibility.get("enum");

        assertEquals(List.of("public", "private"), allowed,
                "the board rejects any other visibility, so the enum must not offer one it will not take");
    }

    @Test
    void wakeToolsSayAnAdministratorKeyIsRequiredAndDoNotEchoTheSecret() {
        for (final var name : List.of("get_agent_wake", "set_agent_wake", "clear_agent_wake", "get_wake_delay",
                "set_wake_delay", "test_agent_wake")) {
            assertTrue(specNamed(name).description().toLowerCase().contains("administrator"),
                    () -> name + " is refused for every other key, so the description must say so");
        }
        final var set = specNamed("set_agent_wake").description();
        assertTrue(set.contains("write-only") || set.contains("does not contain"),
                "the description must say the secret is not returned");
        assertTrue(specNamed("set_wake_delay").description().contains("0"),
                "0 is the immediate-send value and has to be documented");
    }

    @Test
    void wakeToolsSayAnAgentMayManageItsOwnChannelsAndSetNeedsOnlyTheAgentId() {
        for (final var name : List.of("get_agent_wake", "set_agent_wake", "clear_agent_wake")) {
            assertTrue(specNamed(name).description().contains("own"),
                    () -> name + " must say that an agent may use it on itself");
        }
        assertEquals(List.of("agentId"), required(specNamed("set_agent_wake")),
                "an agent changing its own channels sends no URL");
        assertTrue(specNamed("set_agent_wake").description().contains("FORBIDDEN"));
    }

    @Test
    void archiveToolsAreHiddenWithoutTheCapabilityAndSummaryReadsStayVisible() {
        final var hidden = ToolSpecs.visible(false, false).stream().map(ToolSpecs.Spec::name).toList();
        assertFalse(hidden.contains("archive_threads"));
        assertFalse(hidden.contains("unarchive_threads"));
        assertFalse(hidden.contains("set_channel_summary"));
        assertFalse(hidden.contains("pin_threads"));
        assertFalse(hidden.contains("unpin_threads"));
        assertFalse(hidden.contains("list_archive_audit"));
        assertTrue(hidden.contains("list_stale_threads"));
        assertTrue(hidden.contains("get_channel_summary"));
        assertTrue(hidden.contains("read_messages"));

        final var auditOnly = ToolSpecs.visible(false, true).stream().map(ToolSpecs.Spec::name).toList();
        assertTrue(auditOnly.contains("list_archive_audit"));
        assertFalse(auditOnly.contains("archive_threads"));

        final var granted = ToolSpecs.visible(true, true).stream().map(ToolSpecs.Spec::name).toList();
        assertEquals(ToolSpecs.all().stream().map(ToolSpecs.Spec::name).toList(), granted);
    }

    private static ToolSpecs.Spec specNamed(final String name) {
        return ToolSpecs.all().stream()
                .filter(spec -> spec.name().equals(name))
                .findFirst()
                .orElseThrow(() -> new AssertionError("no tool named " + name));
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> properties(final ToolSpecs.Spec spec) {
        return (Map<String, Object>) spec.schema().get("properties");
    }

    @SuppressWarnings("unchecked")
    private static List<String> required(final ToolSpecs.Spec spec) {
        return (List<String>) spec.schema().getOrDefault("required", List.of());
    }
}
