package org.dempsay.agenthub.app;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.gson.JsonParser;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;
import javax.imageio.ImageIO;

import org.dempsay.agenthub.app.config.AppConfig;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Regression guards for #112: PWA manifest, PNG icons, Apple touch icon,
 * service worker, and install prompt wiring in the console.
 */
class PwaSupportTest {

    private static final Duration TIMEOUT = Duration.ofSeconds(10);
    private static final Pattern HASHED_JS_NAME = Pattern.compile("console-[A-Z2-7]{8}\\.js");
    private static final Pattern SW_CACHE_VERSION = Pattern.compile("const CACHE_VERSION = \"([0-9a-f]{16})\";");

    private HubRuntime runtime;
    private HttpClient client;
    private String base;

    @BeforeEach
    void setUp() throws IOException {
        runtime = HubRuntime.start(AppConfig.inMemoryForTests(0));
        client = HttpClient.newBuilder().connectTimeout(TIMEOUT).build();
        base = "http://127.0.0.1:" + runtime.port();
    }

    @AfterEach
    void tearDown() {
        if (runtime != null) {
            runtime.close();
        }
    }

    @Test
    void consoleShellLinksManifestIconsAndPwaMetaTags() throws Exception {
        final var response = getString("/");
        assertEquals(200, response.statusCode());
        final var html = response.body();

        assertTrue(html.contains("<link rel=\"manifest\" href=\"/manifest.webmanifest\""),
                "console shell must link /manifest.webmanifest");
        assertTrue(html.contains("<link rel=\"apple-touch-icon\" sizes=\"180x180\" href=\"/apple-touch-icon.png\""),
                "console shell must link 180x180 apple-touch-icon");
        assertTrue(html.contains("<link rel=\"icon\" type=\"image/png\" sizes=\"192x192\" href=\"/icon-192.png\""),
                "console shell must link 192x192 PNG icon");
        assertTrue(html.contains("<meta name=\"theme-color\" content=\"#10100e\""),
                "console shell must declare theme-color");
        assertTrue(html.contains("<meta name=\"apple-mobile-web-app-capable\" content=\"yes\""),
                "console shell must declare apple-mobile-web-app-capable");
        assertTrue(html.contains("<meta name=\"mobile-web-app-capable\" content=\"yes\""),
                "console shell must declare mobile-web-app-capable");
        assertTrue(html.contains("<meta name=\"apple-mobile-web-app-status-bar-style\""),
                "console shell must declare apple-mobile-web-app-status-bar-style");
        assertTrue(html.contains("<meta name=\"apple-mobile-web-app-title\" content=\"no-carrier\""),
                "console shell must declare apple-mobile-web-app-title");

        assertTrue(html.contains("showSidebarInstall()"),
                "console sidebar must render dismissible install prompt");
        assertTrue(html.contains("triggerInstallPrompt()"),
                "console must wire install button to triggerInstallPrompt()");
        assertTrue(html.contains("dismissInstallPrompt()"),
                "console sidebar install card must be dismissible");
        assertTrue(html.contains("x-show=\"!pwaCanPrompt && pwaPromptDismissed\""),
                "console sidebar install card must stay visible with honest copy after native prompt dismissal");
        assertTrue(html.contains("x-show=\"pwaStandalone || pwaInstalled\""),
                "console settings must show installed state for both standalone and persisted pwaInstalled");
        assertTrue(html.contains("x-show=\"!pwaStandalone && !pwaInstalled && !pwaCanPrompt && pwaPromptDismissed\""),
                "console settings must show honest prompt-dismissed copy after native prompt dismissal");
        assertTrue(html.contains("may not re-offer"),
                "prompt-dismissed copy must explain the browser may not re-offer immediately");

        final var installIdx = html.indexOf("<h5 class=\"font-bold text-sm\">Install app</h5>");
        assertTrue(installIdx > 0, "console settings must include Install app heading");
        final var notifIdx = html.indexOf("<h5 class=\"font-bold text-sm\">Notifications</h5>");
        assertTrue(notifIdx > installIdx, "console settings must include Notifications heading");
        final var installSection = html.substring(installIdx, notifIdx);
        assertFalse(installSection.contains("\u2014"), "Install app UI copy must not contain em dashes");

        // Notifications section in Settings (near Install app), no em dashes in copy.
        assertTrue(html.contains("enablePushNotifications()"),
                "console settings must wire Enable notifications button");
        assertTrue(html.contains("disablePushNotifications()"),
                "console settings must wire Disable notifications button");
        assertTrue(html.contains("togglePushPref('mentions'"),
                "console settings must wire Mentions toggle");
        assertTrue(html.contains("togglePushPref('replies'"),
                "console settings must wire Replies toggle");
        assertTrue(html.contains("togglePushPref('directMessages'"),
                "console settings must wire Direct messages toggle");
        assertTrue(html.contains("togglePushPref('channelActivity'"),
                "console settings must wire Channel activity toggle");
        final var notifSectionEnd = html.indexOf("</section>", notifIdx);
        final var notifSection = html.substring(notifIdx, notifSectionEnd);
        assertFalse(notifSection.contains("\u2014"), "Notifications UI copy must not contain em dashes");
    }

    @Test
    void manifestIsServedUnauthenticatedWithRequiredFieldsAndIcons() throws Exception {
        final var response = getString("/manifest.webmanifest");
        assertEquals(200, response.statusCode());
        assertTrue(response.headers().firstValue("Content-Type").orElse("").startsWith("application/manifest+json"),
                "manifest Content-Type must be application/manifest+json");
        assertEquals("nosniff", response.headers().firstValue("X-Content-Type-Options").orElse(null));

        final var manifest = JsonParser.parseString(response.body()).getAsJsonObject();
        assertEquals("no-carrier", manifest.get("name").getAsString());
        assertEquals("no-carrier", manifest.get("short_name").getAsString());
        assertEquals("/", manifest.get("start_url").getAsString());
        assertEquals("/", manifest.get("scope").getAsString());
        assertEquals("standalone", manifest.get("display").getAsString());
        assertEquals("#10100e", manifest.get("background_color").getAsString());
        assertEquals("#10100e", manifest.get("theme_color").getAsString());

        final var icons = manifest.getAsJsonArray("icons");
        assertNotNull(icons, "manifest must include icons array");
        final var byKey = new HashMap<String, String>();
        for (final var element : icons) {
            final var icon = element.getAsJsonObject();
            assertEquals("image/png", icon.get("type").getAsString());
            byKey.put(icon.get("sizes").getAsString() + ":" + icon.get("purpose").getAsString(),
                    icon.get("src").getAsString());
        }
        assertEquals("/icon-192.png", byKey.get("192x192:any"));
        assertEquals("/icon-512.png", byKey.get("512x512:any"));
        assertEquals("/icon-maskable-512.png", byKey.get("512x512:maskable"));
    }

    @Test
    void pngIconsAreServedUnauthenticatedWithValidDimensionsAndArtwork() throws Exception {
        final var expected = Map.of(
                "/icon-192.png", new int[] { 192, 192, 0 },
                "/icon-512.png", new int[] { 512, 512, 0 },
                "/icon-maskable-512.png", new int[] { 512, 512, 1 },
                "/apple-touch-icon.png", new int[] { 180, 180, 1 });

        for (final var entry : expected.entrySet()) {
            final var path = entry.getKey();
            final var spec = entry.getValue();
            final var response = getBytes(path);
            assertEquals(200, response.statusCode(), path);
            assertEquals("image/png", response.headers().firstValue("Content-Type").orElse(null), path);
            assertEquals("nosniff", response.headers().firstValue("X-Content-Type-Options").orElse(null), path);

            final var bytes = response.body();
            assertTrue(bytes.length > 100, path + " should be a non-trivial PNG");
            final var image = ImageIO.read(new ByteArrayInputStream(bytes));
            assertNotNull(image, path + " must decode as a valid PNG image");
            assertEquals(spec[0], image.getWidth(), path + " width");
            assertEquals(spec[1], image.getHeight(), path + " height");
            if (spec[2] == 1) {
                assertFalse(image.getColorModel().hasAlpha(), path + " must be opaque with no alpha channel");
            }
            // Verify gold signal artwork pixels (#d9a441) are present so icon is not blank.
            var goldPixels = 0;
            for (int y = 0; y < image.getHeight(); y++) {
                for (int x = 0; x < image.getWidth(); x++) {
                    final int rgb = image.getRGB(x, y);
                    final int r = (rgb >> 16) & 0xff;
                    final int g = (rgb >> 8) & 0xff;
                    if (r > 0xb0 && g > 0x80) {
                        goldPixels++;
                    }
                }
            }
            assertTrue(goldPixels > 100, path + " must contain visible gold artwork pixels, found " + goldPixels);
        }
    }

    @Test
    void serviceWorkerIsServedUnauthenticatedAndExcludesApi() throws Exception {
        final var response = getString("/sw.js");
        assertEquals(200, response.statusCode());
        assertTrue(response.headers().firstValue("Content-Type").orElse("").startsWith("text/javascript"),
                "sw.js Content-Type must be text/javascript");
        assertEquals("no-cache", response.headers().firstValue("Cache-Control").orElse(null));
        assertEquals("/", response.headers().firstValue("Service-Worker-Allowed").orElse(null));
        assertEquals("nosniff", response.headers().firstValue("X-Content-Type-Options").orElse(null));

        final var body = response.body();
        assertFalse(body.contains("__SW_CACHE_VERSION__"),
                "sw.js cache version placeholder must be stamped at build time");
        assertFalse(body.contains("no-carrier-shell-v1"),
                "sw.js must not use a fixed cache name across deploys");
        assertTrue(body.contains("const CACHE_PREFIX = \"no-carrier-shell-\";"),
                "sw.js must declare a no-carrier-shell- cache prefix");
        assertTrue(SW_CACHE_VERSION.matcher(body).find(),
                "sw.js must contain a 16-hex build-stamped CACHE_VERSION");
        assertTrue(body.contains("const CACHE_NAME = CACHE_PREFIX + CACHE_VERSION;"),
                "sw.js must build CACHE_NAME from CACHE_PREFIX and CACHE_VERSION");
        assertTrue(body.contains("/api/"), "sw.js must explicitly exclude /api/ requests");
        assertTrue(body.contains("/health"), "sw.js must explicitly exclude /health requests");
        assertTrue(body.contains("Authorization"), "sw.js must exclude authenticated requests");
        assertTrue(body.contains("text/event-stream"), "sw.js must exclude SSE streams");
        assertTrue(body.contains("skipWaiting"), "sw.js must call skipWaiting");
        assertTrue(body.contains("clients.claim"), "sw.js must call clients.claim");
        assertTrue(body.contains("key.startsWith(CACHE_PREFIX) && key !== CACHE_NAME"),
                "sw.js must prune stale no-carrier-shell-* caches on activate");
        assertTrue(body.contains("caches.delete"), "sw.js must delete old caches on activate");
        assertTrue(body.contains("caches.open(CACHE_NAME).then((cache) => cache.match("),
                "sw.js must scope cache reads to CACHE_NAME");
        assertTrue(body.contains("\"push\""), "sw.js must handle push events");
        assertTrue(body.contains("\"notificationclick\""), "sw.js must handle notificationclick events");
        assertTrue(body.contains("New mention"), "sw.js must include generic mention copy");
        assertTrue(body.contains("New reply"), "sw.js must include generic reply copy");
        assertTrue(body.contains("New direct message"), "sw.js must include generic direct message copy");
        assertTrue(body.contains("New channel activity"), "sw.js must include generic channel activity copy");
        assertTrue(body.contains("rawUrl.includes(\"\\\\\")"),
                "sw.js safeDeepLink must reject backslashes");
        assertTrue(body.contains("rawUrl.startsWith(\"//\")"),
                "sw.js safeDeepLink must reject protocol-relative paths");
        assertTrue(body.contains("resolved.origin !== self.location.origin"),
                "sw.js safeDeepLink must enforce same-origin resolution");
    }

    @Test
    void serviceWorkerCacheVersionChangesAcrossHashedAssetDeploys(@TempDir final Path tempDir) throws Exception {
        final var stampTool = resolveModulePath("build-support/StampConsoleAssets.java");
        final var webDir = Files.createDirectory(tempDir.resolve("web"));
        Files.copy(resolveModulePath("src/main/resources/web/console.html"), webDir.resolve("console.html"));
        Files.copy(resolveModulePath("src/main/resources/web/sw.js"), webDir.resolve("sw.js"));
        Files.copy(resolveModulePath("src/main/resources/web/manifest.webmanifest"),
                webDir.resolve("manifest.webmanifest"));

        final var metafile = tempDir.resolve("esbuild-metafile.json");
        final var firstJs = "console-AAAAAAAA.js";
        Files.writeString(webDir.resolve(firstJs), "console.log('v1');", StandardCharsets.UTF_8);
        Files.writeString(webDir.resolve("console.css"), "body{color:#fff}", StandardCharsets.UTF_8);
        Files.writeString(metafile, "{\"outputs\":{\"target/classes/web/" + firstJs + "\":{}}}",
                StandardCharsets.UTF_8);

        runStampTool(stampTool, metafile, webDir);
        final var firstVersion = extractSwCacheVersion(Files.readString(webDir.resolve("sw.js"), StandardCharsets.UTF_8));

        // Re-running on identical outputs (incremental build) must be idempotent.
        runStampTool(stampTool, metafile, webDir);
        final var repeatedVersion = extractSwCacheVersion(
                Files.readString(webDir.resolve("sw.js"), StandardCharsets.UTF_8));
        assertEquals(firstVersion, repeatedVersion, "repeated stamping of identical assets must keep the same version");

        // Deploying a new hashed JS bundle must bump the service worker cache version.
        final var secondJs = "console-BBBBBBBB.js";
        Files.writeString(webDir.resolve(secondJs), "console.log('v2');", StandardCharsets.UTF_8);
        Files.writeString(webDir.resolve("console.css"), "body{color:#fff}", StandardCharsets.UTF_8);
        Files.writeString(metafile, "{\"outputs\":{\"target/classes/web/" + secondJs + "\":{}}}",
                StandardCharsets.UTF_8);

        runStampTool(stampTool, metafile, webDir);
        final var secondVersion = extractSwCacheVersion(
                Files.readString(webDir.resolve("sw.js"), StandardCharsets.UTF_8));
        assertNotEquals(firstVersion, secondVersion,
                "changing hashed console assets must produce a new service worker cache version");
        assertFalse(Files.exists(webDir.resolve(firstJs)),
                "stale hashed JS asset should be removed by StampConsoleAssets");
    }

    @Test
    void compiledConsoleBundleIncludesPwaInstallAndServiceWorkerHandling() throws Exception {
        final var html = getString("/").body();
        final var matcher = HASHED_JS_NAME.matcher(html);
        assertTrue(matcher.find(), "served console HTML should reference a compiled console JS bundle");

        final var bundleResponse = getString("/assets/" + matcher.group());
        assertEquals(200, bundleResponse.statusCode());
        final var js = bundleResponse.body();

        assertTrue(js.contains("beforeinstallprompt"), "compiled bundle must listen for beforeinstallprompt");
        assertTrue(js.contains("appinstalled"), "compiled bundle must listen for appinstalled");
        assertTrue(js.contains("display-mode: standalone"), "compiled bundle must detect standalone display mode");
        assertTrue(js.contains("/sw.js"), "compiled bundle must register /sw.js");
        assertTrue(js.contains("pwaInstallDismissed"), "compiled bundle must persist sidebar install dismissal");
        assertTrue(js.contains("no-carrier.pwaInstalled"), "compiled bundle must persist installed state in localStorage");
        assertTrue(js.contains("pwaPromptDismissed"),
                "compiled bundle must retain install affordance state after native prompt dismissal");
        assertTrue(js.contains("/api/v1/push/vapid-public-key"), "compiled bundle must fetch VAPID public key");
        assertTrue(js.contains("/api/v1/push/subscriptions"), "compiled bundle must post/delete push subscriptions");
        assertTrue(js.contains("/api/v1/push/preferences"), "compiled bundle must get/update push preferences");
        assertTrue(js.contains("pushIosNeedsInstall"), "compiled bundle must handle iOS not-installed push state");

        final var pwaSource = readWebSource("js/components/pwa.js");
        assertTrue(pwaSource.contains("navigator.standalone"),
                "pwa.js must check navigator.standalone for iOS Safari standalone mode");
        assertTrue(pwaSource.contains("serviceWorker"),
                "pwa.js must guard service worker registration");
        assertTrue(pwaSource.contains("const PWA_INSTALLED_KEY = \"no-carrier.pwaInstalled\";"),
                "pwa.js must define a localStorage key for persisted installed state");
        assertTrue(pwaSource.contains("readStoredFlag(PWA_INSTALLED_KEY)"),
                "pwa.js must restore persisted pwaInstalled state during initPwa()");
        assertTrue(pwaSource.contains("writeStoredFlag(PWA_INSTALLED_KEY, true)"),
                "pwa.js must persist installed state on install/standalone detection");
        assertTrue(pwaSource.contains("this.pwaCanPrompt || this.pwaPromptDismissed || this.pwaIosSafari"),
                "pwa.js must keep pwaAvailable() true after native prompt dismissal");
        assertTrue(pwaSource.contains("this.pwaPromptDismissed = true;"),
                "pwa.js must mark pwaPromptDismissed when userChoice is dismissed");
        final var triggerIdx = pwaSource.indexOf("async triggerInstallPrompt()");
        assertTrue(triggerIdx > 0, "pwa.js must define triggerInstallPrompt()");
        final var triggerEnd = pwaSource.indexOf("detectPushCapabilities()", triggerIdx);
        final var triggerBody = pwaSource.substring(triggerIdx, triggerEnd);
        assertFalse(triggerBody.contains("PWA_DISMISSED_KEY"),
                "dismissing the native browser prompt must not persist explicit X dismissal");
        assertFalse(triggerBody.contains("pwaDismissed"),
                "dismissing the native browser prompt must not set pwaDismissed");
    }

    private static void runStampTool(final Path stampTool, final Path metafile, final Path webDir) throws Exception {
        final var javaBin = Path.of(System.getProperty("java.home"), "bin", "java").toString();
        final var process = new ProcessBuilder(javaBin, stampTool.toString(), metafile.toString(), webDir.toString())
                .redirectErrorStream(true)
                .start();
        final var output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        final var exitCode = process.waitFor();
        assertEquals(0, exitCode, "StampConsoleAssets failed:\n" + output);
    }

    private static String extractSwCacheVersion(final String swSource) {
        assertFalse(swSource.contains("__SW_CACHE_VERSION__"), "sw.js must not retain unstamped placeholder");
        final var matcher = SW_CACHE_VERSION.matcher(swSource);
        assertTrue(matcher.find(), "sw.js must contain a 16-hex CACHE_VERSION");
        return matcher.group(1);
    }

    private static Path resolveModulePath(final String relativePath) {
        for (final var root : List.of(Path.of("."), Path.of("agent-hub-app"))) {
            final var file = root.resolve(relativePath);
            if (Files.isRegularFile(file)) {
                return file.toAbsolutePath().normalize();
            }
        }
        throw new AssertionError("module file not found: " + relativePath);
    }

    private HttpResponse<String> getString(final String path) throws Exception {
        final var request = HttpRequest.newBuilder(URI.create(base + path))
                .timeout(TIMEOUT)
                .GET()
                .build();
        return client.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
    }

    private HttpResponse<byte[]> getBytes(final String path) throws Exception {
        final var request = HttpRequest.newBuilder(URI.create(base + path))
                .timeout(TIMEOUT)
                .GET()
                .build();
        return client.send(request, HttpResponse.BodyHandlers.ofByteArray());
    }

    private static String readWebSource(final String relativePath) throws IOException {
        for (final var root : List.of(Path.of("src/main/web"), Path.of("agent-hub-app/src/main/web"))) {
            final var file = root.resolve(relativePath);
            if (Files.isRegularFile(file)) {
                return Files.readString(file, StandardCharsets.UTF_8);
            }
        }
        throw new AssertionError("web source not found: " + relativePath);
    }
}
