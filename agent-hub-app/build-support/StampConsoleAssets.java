import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Build-only step for cache-busting the console assets (#71); run from
 * {@code agent-hub-app/pom.xml} as a single-file Java program at
 * {@code process-classes} and never packaged in the jar.
 *
 * <p>Reads esbuild's metafile once to learn the emitted entry bundle
 * ({@code console-[A-Z2-7]{8}.js}) and any code-split chunks
 * ({@code chunk-[A-Z2-7]{8}.js}), hashes the compiled {@code console.css}
 * intermediate (SHA-256, first 16 lowercase hex chars) to
 * {@code console-<hash>.css}, deletes stale or unhashed console assets left by
 * incremental builds, stamps both hashed names into {@code console.html}, and
 * stamps a deterministic cache version derived from the current shell and
 * hashed console assets into {@code sw.js}.
 */
final class StampConsoleAssets {

    private static final Pattern JS_NAME = Pattern.compile("console-[A-Z2-7]{8}\\.js");
    private static final Pattern CHUNK_NAME = Pattern.compile("chunk-[A-Z2-7]{8}\\.js");
    private static final Pattern CSS_NAME = Pattern.compile("console-[0-9a-f]{16}\\.css");
    private static final Pattern OUTPUT_KEY = Pattern.compile(
            "\"(?:[^\"]+[/\\\\])?((?:console|chunk)-[A-Z2-7]{8}\\.js)\"\\s*:\\s*\\{");
    private static final String JS_TOKEN = "__CONSOLE_JS_ASSET__";
    private static final String CSS_TOKEN = "__CONSOLE_CSS_ASSET__";
    private static final String SW_CACHE_TOKEN = "__SW_CACHE_VERSION__";
    private static final Pattern SW_CACHE_VERSION_LINE = Pattern.compile(
            "const CACHE_VERSION = \"(?:__SW_CACHE_VERSION__|[0-9a-f]{16})\";");

    private record JsOutputs(String entryName, Set<String> chunkNames) {
    }

    private StampConsoleAssets() {
    }

    public static void main(final String[] args) throws IOException {
        if (args.length != 2) {
            throw new IllegalArgumentException(
                    "usage: StampConsoleAssets <esbuild-metafile.json> <web-output-directory>");
        }
        final var metafile = Path.of(args[0]);
        final var webDir = Path.of(args[1]);
        final var js = readJsOutputs(metafile, webDir);
        final var intermediateCss = webDir.resolve("console.css");
        final var cssName = resolveCssName(webDir, intermediateCss);
        deleteStaleConsoleAssets(webDir, js.entryName(), cssName, js.chunkNames());
        Files.deleteIfExists(intermediateCss);
        final var stampedHtml = stampHtml(webDir, js.entryName(), cssName);
        final var swVersion = stampServiceWorker(webDir, js.entryName(), cssName, js.chunkNames(), stampedHtml);
        System.out.println("stamped console assets: " + js.entryName() + " " + cssName + " sw=" + swVersion);
    }

    private static JsOutputs readJsOutputs(final Path metafile, final Path webDir) throws IOException {
        final var json = Files.readString(metafile, StandardCharsets.UTF_8);
        final int outputsAt = json.indexOf("\"outputs\"");
        if (outputsAt < 0) {
            throw new IllegalStateException("esbuild metafile has no \"outputs\" section");
        }
        final var matcher = OUTPUT_KEY.matcher(json.substring(outputsAt));
        final var entries = new ArrayList<String>();
        final var chunks = new HashSet<String>();
        while (matcher.find()) {
            final var name = matcher.group(1);
            if (JS_NAME.matcher(name).matches()) {
                entries.add(name);
            } else if (CHUNK_NAME.matcher(name).matches()) {
                chunks.add(name);
            }
        }
        if (entries.size() != 1) {
            throw new IllegalStateException(
                    "expected exactly one console-[hash].js output in esbuild metafile, found: " + entries);
        }
        final var entryName = entries.get(0);
        if (!Files.isRegularFile(webDir.resolve(entryName))) {
            throw new IllegalStateException("metafile bundle is missing from the web output directory: " + entryName);
        }
        for (final var chunk : chunks) {
            if (!Files.isRegularFile(webDir.resolve(chunk))) {
                throw new IllegalStateException("metafile chunk is missing from the web output directory: " + chunk);
            }
        }
        return new JsOutputs(entryName, chunks);
    }

    private static String resolveCssName(final Path webDir, final Path intermediate) throws IOException {
        if (Files.isRegularFile(intermediate)) {
            final var bytes = Files.readAllBytes(intermediate);
            final String hex;
            try {
                hex = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
            } catch (final NoSuchAlgorithmException e) {
                throw new IllegalStateException("SHA-256 is required to hash the console CSS", e);
            }
            final var name = "console-" + hex.substring(0, 16) + ".css";
            Files.write(webDir.resolve(name), bytes);
            return name;
        }
        final var existing = new ArrayList<String>();
        try (final var stream = Files.list(webDir)) {
            stream.map(path -> path.getFileName().toString())
                    .filter(name -> CSS_NAME.matcher(name).matches())
                    .forEach(existing::add);
        }
        if (existing.size() != 1) {
            throw new IllegalStateException(
                    "expected the compiled console.css intermediate or exactly one hashed CSS file in " + webDir);
        }
        return existing.get(0);
    }

    private static void deleteStaleConsoleAssets(final Path webDir, final String jsName, final String cssName,
            final Set<String> chunkNames) throws IOException {
        final List<Path> stale = new ArrayList<>();
        try (final DirectoryStream<Path> stream = Files.newDirectoryStream(webDir)) {
            for (final var entry : stream) {
                final var name = entry.getFileName().toString();
                final var staleEntry = (JS_NAME.matcher(name).matches() && !name.equals(jsName))
                        || (CSS_NAME.matcher(name).matches() && !name.equals(cssName))
                        || name.equals("console.js");
                final var staleChunk = CHUNK_NAME.matcher(name).matches() && !chunkNames.contains(name);
                if (staleEntry || staleChunk) {
                    stale.add(entry);
                }
            }
        }
        for (final var entry : stale) {
            Files.deleteIfExists(entry);
        }
    }

    private static String stampHtml(final Path webDir, final String jsName, final String cssName) throws IOException {
        final var htmlPath = webDir.resolve("console.html");
        final var html = Files.readString(htmlPath, StandardCharsets.UTF_8);
        var stamped = stampAsset(html, JS_TOKEN, JS_NAME, jsName);
        stamped = stampAsset(stamped, CSS_TOKEN, CSS_NAME, cssName);
        if (!stamped.contains("/assets/" + jsName) || !stamped.contains("/assets/" + cssName)) {
            throw new IllegalStateException(
                    "console.html does not reference the hashed asset names " + jsName + " / " + cssName);
        }
        if (stamped.contains("__CONSOLE_")) {
            throw new IllegalStateException("console.html still contains an unstamped asset placeholder");
        }
        Files.writeString(htmlPath, stamped, StandardCharsets.UTF_8);
        return stamped;
    }

    private static String stampServiceWorker(final Path webDir, final String jsName, final String cssName,
            final Set<String> chunkNames, final String stampedHtml) throws IOException {
        final var swPath = webDir.resolve("sw.js");
        if (!Files.isRegularFile(swPath)) {
            throw new IllegalStateException("sw.js is missing from the web output directory: " + swPath);
        }
        final var sw = Files.readString(swPath, StandardCharsets.UTF_8);
        final var matcher = SW_CACHE_VERSION_LINE.matcher(sw);
        if (!matcher.find()) {
            throw new IllegalStateException(
                    "sw.js references neither " + SW_CACHE_TOKEN + " nor a stamped cache version");
        }
        final var normalizedSw = matcher.replaceAll(
                Matcher.quoteReplacement("const CACHE_VERSION = \"" + SW_CACHE_TOKEN + "\";"));
        final var cacheVersion = computeServiceWorkerCacheVersion(
                webDir, jsName, cssName, chunkNames, stampedHtml, normalizedSw);
        final var stampedSw = normalizedSw.replace(SW_CACHE_TOKEN, cacheVersion);
        if (!stampedSw.contains("const CACHE_VERSION = \"" + cacheVersion + "\";")
                || stampedSw.contains(SW_CACHE_TOKEN)) {
            throw new IllegalStateException("sw.js still contains an unstamped cache version placeholder");
        }
        Files.writeString(swPath, stampedSw, StandardCharsets.UTF_8);
        return cacheVersion;
    }

    private static String computeServiceWorkerCacheVersion(final Path webDir, final String jsName,
            final String cssName, final Set<String> chunkNames, final String stampedHtml,
            final String normalizedSw) throws IOException {
        final MessageDigest digest;
        try {
            digest = MessageDigest.getInstance("SHA-256");
        } catch (final NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is required to version the service worker cache", e);
        }
        updateDigest(digest, "js:" + jsName + "\n");
        updateDigest(digest, "css:" + cssName + "\n");
        final var sortedChunks = new ArrayList<>(chunkNames);
        Collections.sort(sortedChunks);
        for (final var chunk : sortedChunks) {
            updateDigest(digest, "chunk:" + chunk + "\n");
        }
        updateDigest(digest, "html:");
        updateDigest(digest, stampedHtml);
        updateDigest(digest, "\nsw:");
        updateDigest(digest, normalizedSw);
        final var manifestPath = webDir.resolve("manifest.webmanifest");
        if (Files.isRegularFile(manifestPath)) {
            updateDigest(digest, "\nmanifest:");
            digest.update(Files.readAllBytes(manifestPath));
        }
        return HexFormat.of().formatHex(digest.digest()).substring(0, 16);
    }

    private static void updateDigest(final MessageDigest digest, final String text) {
        digest.update(text.getBytes(StandardCharsets.UTF_8));
    }

    private static String stampAsset(final String html, final String token, final Pattern hashedName,
            final String name) {
        final var placeholder = "/assets/" + token;
        final var replacement = "/assets/" + name;
        if (html.contains(placeholder)) {
            return html.replace(placeholder, replacement);
        }
        final var matcher = Pattern.compile("/assets/" + hashedName.pattern()).matcher(html);
        if (matcher.find()) {
            return matcher.replaceAll(Matcher.quoteReplacement(replacement));
        }
        throw new IllegalStateException(
                "console.html references neither " + placeholder + " nor a hashed asset for " + name);
    }
}
