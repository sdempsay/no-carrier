package org.dempsay.agenthub.store;

import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonDeserializer;
import com.google.gson.JsonElement;
import com.google.gson.JsonParser;

import org.dempsay.agenthub.api.model.AgentCredentialDto;
import org.dempsay.agenthub.api.model.AgentDto;
import org.dempsay.agenthub.api.model.ArchiveAuditDto;
import org.dempsay.agenthub.api.model.AuditEntryDto;
import org.dempsay.agenthub.api.model.ChannelDto;
import org.dempsay.agenthub.api.model.ChannelMembershipDto;
import org.dempsay.agenthub.api.model.HubSettingsDto;
import org.dempsay.agenthub.api.model.MessageDto;
import org.dempsay.agenthub.api.model.PushSubscriptionDto;
import org.dempsay.agenthub.api.model.ReadCursorDto;
import org.dempsay.utils.exceptional.api.ExceptionalResource;
import org.dempsay.utils.exceptional.api.ExceptionalSupplier;

/**
 * Explains which filesystem DTO document the Aether filesystem stores cannot read.
 *
 * <p>The stores report a failed read as a bare failure: {@code list()} answers
 * "Failed to read document during list: &lt;file name&gt;" with no cause, and the singleton
 * store answers "Failed to read singleton". Neither names the directory nor says what is
 * wrong with the file, so a caller that only sees the failure cannot tell a corrupt
 * document from an empty store. This scan walks the same layout the stores read
 * ({@code {root}/{Type}/{id}.json} and {@code {root}/{Type}/_singleton.json}) and reports
 * every unreadable file with its exact path and the underlying reason.
 *
 * <p>The type list mirrors the {@code @AetherStoreProviders} declaration in
 * {@code org.dempsay.agenthub.store.fs.package-info}; a type added there belongs here too.
 *
 * @author Shawn Dempsay {@literal <shawn@dempsay.org>}
 * @since 1.1.0
 */
public final class DtoStoreDiagnostics {
    private static final String SINGLETON_FILE = "_singleton.json";

    /** Multi-instance DTO directories, keyed by the directory name the stores use. */
    private static final Map<String, Class<?>> RESOURCE_TYPES = resourceTypes();

    /** Singleton DTO directories, keyed by the directory name the stores use. */
    private static final Map<String, Class<?>> SINGLETON_TYPES = singletonTypes();

    /** Reads the envelope the way the stores do, including the ISO-8601 instants. */
    private static final Gson ENVELOPE_GSON = new GsonBuilder()
            .registerTypeAdapter(Instant.class, (JsonDeserializer<Instant>) (json, type, context) ->
                    json.isJsonNull() ? null : Instant.parse(json.getAsString()))
            .create();

    /** Reads the resource payload the way the stores do. */
    private static final Gson RESOURCE_GSON = new Gson();

    private DtoStoreDiagnostics() {
    }

    /**
     * One DTO document the filesystem stores cannot read.
     *
     * @param path the exact file that cannot be read
     * @param reason what is wrong with it, in operator terms
     */
    public record DtoFileProblem(Path path, String reason) {
        @Override
        public String toString() {
            return path + ": " + reason;
        }
    }

    /**
     * Scans every DTO directory under {@code dataDir} for documents the filesystem stores
     * cannot read. A missing directory is not a problem: the stores treat it as empty.
     *
     * @param dataDir persistence root
     * @return every unreadable document, ordered by directory then file name; empty when
     *         every document is readable
     */
    public static List<DtoFileProblem> scan(final Path dataDir) {
        final var problems = new ArrayList<DtoFileProblem>();
        for (final var entry : RESOURCE_TYPES.entrySet()) {
            problems.addAll(scanDirectory(dataDir.resolve(entry.getKey()), entry.getValue(), "*.json"));
        }
        for (final var entry : SINGLETON_TYPES.entrySet()) {
            problems.addAll(scanDirectory(dataDir.resolve(entry.getKey()), entry.getValue(), SINGLETON_FILE));
        }
        return List.copyOf(problems);
    }

    private static List<DtoFileProblem> scanDirectory(final Path directory, final Class<?> type, final String glob) {
        if (!Files.isDirectory(directory)) {
            return List.of();
        }
        final var failure = new AtomicReference<Exception>();
        final var listed = ExceptionalResource.<DirectoryStream<Path>, List<DtoFileProblem>>of(
                () -> Files.newDirectoryStream(directory, glob),
                stream -> {
                    final var problems = new ArrayList<DtoFileProblem>();
                    for (final var file : stream) {
                        inspect(file, type).ifPresent(problems::add);
                    }
                    problems.sort(Comparator.comparing(problem -> problem.path().getFileName().toString()));
                    return problems;
                }).with(failure::set).execute();
        if (listed.wasError()) {
            return List.of(new DtoFileProblem(directory, "cannot list directory: " + describe(failure.get())));
        }
        return listed.response();
    }

    private static Optional<DtoFileProblem> inspect(final Path file, final Class<?> type) {
        final var failure = new AtomicReference<Exception>();
        final var read = ExceptionalSupplier.of(() -> Files.readString(file, StandardCharsets.UTF_8))
                .with(failure::set).execute();
        if (read.wasError()) {
            return Optional.of(new DtoFileProblem(file, "unreadable file: " + describe(failure.get())));
        }
        final var text = read.response();
        if (text.isEmpty()) {
            return Optional.of(new DtoFileProblem(file, "file is empty (0 bytes)"));
        }
        if (text.isBlank()) {
            return Optional.of(new DtoFileProblem(file, "file holds no JSON content"));
        }
        final var parseFailure = new AtomicReference<Exception>();
        final var parsed = ExceptionalSupplier.of(() -> JsonParser.parseString(text))
                .with(parseFailure::set).execute();
        if (parsed.wasError()) {
            return Optional.of(new DtoFileProblem(file, "malformed JSON: " + describe(parseFailure.get())));
        }
        final var element = parsed.response();
        if (!element.isJsonObject()) {
            return Optional.of(new DtoFileProblem(file, "malformed JSON: expected an object envelope"));
        }
        final var envelope = element.getAsJsonObject();
        final var metadataProblem = metadataProblem(envelope.get("metadata"));
        if (metadataProblem.isPresent()) {
            return Optional.of(new DtoFileProblem(file, metadataProblem.get()));
        }
        final var resourceProblem = resourceProblem(envelope.get("resource"), type);
        if (resourceProblem.isPresent()) {
            return Optional.of(new DtoFileProblem(file, resourceProblem.get()));
        }
        return Optional.empty();
    }

    private static Optional<String> metadataProblem(final JsonElement metadata) {
        if (Objects.isNull(metadata) || metadata.isJsonNull()) {
            return Optional.of("missing metadata");
        }
        if (!metadata.isJsonObject()) {
            return Optional.of("malformed metadata: expected an object");
        }
        final var failure = new AtomicReference<Exception>();
        final var parsed = ExceptionalSupplier.of(() -> ENVELOPE_GSON.fromJson(metadata, StoredMetadata.class))
                .with(failure::set).execute();
        if (parsed.wasError()) {
            return Optional.of("malformed metadata: " + describe(failure.get()));
        }
        final var meta = parsed.response();
        if (Objects.isNull(meta)) {
            return Optional.of("missing metadata");
        }
        if (Objects.isNull(meta.id()) || meta.id().isBlank()) {
            return Optional.of("metadata has no id");
        }
        return Optional.empty();
    }

    private static Optional<String> resourceProblem(final JsonElement resource, final Class<?> type) {
        if (Objects.isNull(resource) || resource.isJsonNull()) {
            return Optional.of("missing resource");
        }
        final var failure = new AtomicReference<Exception>();
        final var parsed = ExceptionalSupplier.of(() -> RESOURCE_GSON.fromJson(resource, type))
                .with(failure::set).execute();
        if (parsed.wasError()) {
            return Optional.of("malformed " + type.getSimpleName() + " resource: " + describe(failure.get()));
        }
        if (Objects.isNull(parsed.response())) {
            return Optional.of("missing resource");
        }
        return Optional.empty();
    }

    private static String describe(final Exception failure) {
        if (Objects.isNull(failure)) {
            return "unknown error";
        }
        final var cause = Objects.isNull(failure.getCause()) ? failure : failure.getCause();
        final var message = cause.getMessage();
        return Objects.isNull(message) || message.isBlank() ? cause.getClass().getSimpleName() : message;
    }

    private static Map<String, Class<?>> resourceTypes() {
        return byDirectoryName(List.of(
                AgentDto.class,
                AgentCredentialDto.class,
                ChannelDto.class,
                MessageDto.class,
                ReadCursorDto.class,
                ArchiveAuditDto.class,
                AuditEntryDto.class,
                ChannelMembershipDto.class,
                PushSubscriptionDto.class));
    }

    private static Map<String, Class<?>> singletonTypes() {
        return byDirectoryName(List.of(HubSettingsDto.class));
    }

    private static Map<String, Class<?>> byDirectoryName(final List<Class<?>> types) {
        final var byName = new LinkedHashMap<String, Class<?>>();
        for (final var type : types) {
            byName.put(type.getSimpleName(), type);
        }
        return Collections.unmodifiableMap(byName);
    }

    /**
     * Wire format of the envelope metadata the stores write.
     *
     * @param id resource id
     * @param createdAt creation instant
     * @param updatedAt last update instant
     * @param version etag
     * @param createdBy creating principal
     * @param updatedBy last updating principal
     */
    private record StoredMetadata(String id, Instant createdAt, Instant updatedAt, String version,
            String createdBy, String updatedBy) {
    }
}
