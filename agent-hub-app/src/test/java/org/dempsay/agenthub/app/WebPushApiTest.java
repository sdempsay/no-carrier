package org.dempsay.agenthub.app;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.SecureRandom;
import java.security.interfaces.ECPrivateKey;
import java.security.interfaces.ECPublicKey;
import java.security.spec.ECGenParameterSpec;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Predicate;

import org.dempsay.aether.api.store.AetherPersisted;
import org.dempsay.aether.api.store.AetherResourceMetadata;
import org.dempsay.agenthub.api.model.MessageDto;
import org.dempsay.agenthub.app.config.AppConfig;
import org.dempsay.agenthub.app.push.VapidKeys;
import org.dempsay.agenthub.app.push.WebPushEncryptor;
import org.dempsay.agenthub.app.push.WebPushTransport;
import org.dempsay.agenthub.core.PushRules;
import org.dempsay.agenthub.core.port.MessagePort;
import org.dempsay.agenthub.core.port.Outcome;
import org.dempsay.agenthub.core.service.PushSubscriptionService;
import org.dempsay.utils.exceptional.api.ExceptionalResponse;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * End-to-end tests for Web Push subscriptions, preference defaults, classification precedence,
 * channel access enforcement, payload privacy, async non-blocking posting, and 410 cleanup.
 */
class WebPushApiTest {

    private static final Duration TIMEOUT = Duration.ofSeconds(10);

    private HubRuntime runtime;
    private HttpClient client;
    private String base;
    private String adminKey;
    private List<WebPushTransport.PushDeliveryRequest> delivered;
    private AtomicInteger transportStatus;
    private volatile CountDownLatch deliveryGate;
    private volatile CountDownLatch deliveryObserved;

    @BeforeEach
    void setUp() throws Exception {
        delivered = new CopyOnWriteArrayList<>();
        transportStatus = new AtomicInteger(201);
        deliveryGate = null;
        deliveryObserved = null;
        final WebPushTransport fakeTransport = request -> {
            final var gate = deliveryGate;
            if (gate != null) {
                gate.await(5, TimeUnit.SECONDS);
            }
            delivered.add(request);
            final var observed = deliveryObserved;
            if (observed != null) {
                observed.countDown();
            }
            return transportStatus.get();
        };
        runtime = HubRuntime.start(AppConfig.inMemoryForTests(0), fakeTransport);
        client = HttpClient.newBuilder().connectTimeout(TIMEOUT).build();
        base = "http://127.0.0.1:" + runtime.port();
        adminKey = runtime.bootstrapAdminKey();
    }

    @AfterEach
    void tearDown() {
        if (runtime != null) {
            runtime.close();
        }
    }

    @Test
    void pushRoutesRequireAuthenticationAndExposeValidVapidPublicKey() throws Exception {
        assertEquals(401, send("GET", "/api/v1/push/vapid-public-key", null, null).statusCode());
        assertEquals(401, send("GET", "/api/v1/push/subscriptions", null, null).statusCode());
        assertEquals(401, send("POST", "/api/v1/push/subscriptions", "{}", null).statusCode());
        assertEquals(401, send("DELETE", "/api/v1/push/subscriptions", "{}", null).statusCode());
        assertEquals(401, send("GET", "/api/v1/push/preferences", null, null).statusCode());
        assertEquals(401, send("PUT", "/api/v1/push/preferences", "{}", null).statusCode());

        final var res = send("GET", "/api/v1/push/vapid-public-key", null, adminKey);
        assertEquals(200, res.statusCode(), res.body());
        final var pubKey = json(res).get("publicKey").getAsString();
        final var decoded = Base64.getUrlDecoder().decode(pubKey);
        assertEquals(65, decoded.length);
        assertEquals(0x04, decoded[0]);
    }

    @Test
    void subscriptionCrudDefaultsResubscribePreservationAndValidation() throws Exception {
        final var alice = createAgent("alice");
        final var bob = createAgent("bob");
        final var device1 = TestDevice.generate("https://fcm.googleapis.com/fcm/send/alice-1");
        final var device1Rotated = TestDevice.generate("https://fcm.googleapis.com/fcm/send/alice-1");

        // Validation: reject garbage inputs cleanly with 422 (no stack trace).
        for (final var badBody : List.of(
                "",
                "not-json",
                "[]",
                "{}",
                "{\"endpoint\":\"http://fcm.googleapis.com/fcm/send/insecure\",\"keys\":{\"p256dh\":\"" + device1.p256dh + "\",\"auth\":\"" + device1.auth + "\"}}",
                "{\"endpoint\":\"https://fcm.googleapis.com/fcm/send/sub\",\"keys\":{\"p256dh\":\"short\",\"auth\":\"" + device1.auth + "\"}}",
                "{\"endpoint\":\"https://fcm.googleapis.com/fcm/send/sub\",\"keys\":{\"p256dh\":\"" + device1.p256dh + "\",\"auth\":\"short\"}}",
                "{\"endpoint\":\"https://fcm.googleapis.com/fcm/send/sub\",\"keys\":{\"p256dh\":\"" + invalidOffCurveP256dh() + "\",\"auth\":\"" + device1.auth + "\"}}",
                "{\"endpoint\":\"https://fcm.googleapis.com/fcm/send/sub\",\"keys\":{\"p256dh\":\"" + device1.p256dh + "\",\"auth\":\"" + device1.auth + "\"},\"preferences\":{\"mentions\":\"yes\"}}")) {
            final var bad = send("POST", "/api/v1/push/subscriptions", badBody, alice.key());
            assertEquals(422, bad.statusCode(), "Expected 422 for: " + badBody + " got " + bad.body());
            assertFalse(bad.body().contains("Exception"), "Must not expose stack traces or exception names");
        }

        // Create subscription: defaults must have ONLY mentions=true.
        final var created = subscribe(alice.key(), device1, null);
        assertEquals(201, created.statusCode(), created.body());
        final var createdPrefs = json(created).getAsJsonObject("preferences");
        assertTrue(createdPrefs.get("mentions").getAsBoolean(), "mentions default must be true");
        assertFalse(createdPrefs.get("replies").getAsBoolean(), "replies default must be false");
        assertFalse(createdPrefs.get("directMessages").getAsBoolean(), "directMessages default must be false");
        assertFalse(createdPrefs.get("channelActivity").getAsBoolean(), "channelActivity default must be false");

        // Update preferences (reject non-boolean garbage first).
        assertEquals(422, send("PUT", "/api/v1/push/preferences", "{\"replies\":\"nope\"}", alice.key()).statusCode());
        assertEquals(422, send("PUT", "/api/v1/push/preferences", "{}", alice.key()).statusCode());

        final var updatedPrefsRes = send("PUT", "/api/v1/push/preferences",
                "{\"replies\":true,\"directMessages\":true}", alice.key());
        assertEquals(200, updatedPrefsRes.statusCode(), updatedPrefsRes.body());
        final var updatedPrefs = json(updatedPrefsRes).getAsJsonObject("preferences");
        assertTrue(updatedPrefs.get("mentions").getAsBoolean());
        assertTrue(updatedPrefs.get("replies").getAsBoolean());
        assertTrue(updatedPrefs.get("directMessages").getAsBoolean());
        assertFalse(updatedPrefs.get("channelActivity").getAsBoolean());

        // Re-subscribing the same endpoint updates keys and preserves preferences when omitted.
        final var resub = subscribe(alice.key(), device1Rotated, null);
        assertEquals(200, resub.statusCode(), resub.body());
        final var resubPrefs = json(resub).getAsJsonObject("preferences");
        assertTrue(resubPrefs.get("mentions").getAsBoolean());
        assertTrue(resubPrefs.get("replies").getAsBoolean(), "re-subscribe must preserve replies=true");
        assertTrue(resubPrefs.get("directMessages").getAsBoolean(), "re-subscribe must preserve directMessages=true");
        assertFalse(resubPrefs.get("channelActivity").getAsBoolean());

        // Bob cannot delete Alice's subscription.
        final var bobDelete = send("DELETE", "/api/v1/push/subscriptions",
                "{\"endpoint\":\"" + device1.endpoint + "\"}", bob.key());
        assertEquals(404, bobDelete.statusCode());

        // Alice deletes her own subscription.
        final var deleted = send("DELETE", "/api/v1/push/subscriptions",
                "{\"endpoint\":\"" + device1.endpoint + "\"}", alice.key());
        assertEquals(200, deleted.statusCode(), deleted.body());
        assertEquals(0, json(send("GET", "/api/v1/push/subscriptions", null, alice.key()))
                .getAsJsonArray("subscriptions").size());
        // Second delete is 404.
        assertEquals(404, send("DELETE", "/api/v1/push/subscriptions",
                "{\"endpoint\":\"" + device1.endpoint + "\"}", alice.key()).statusCode());
    }

    @Test
    void endpointAllowlistAcceptsKnownPushServicesAndRejectsInternalOrArbitraryHosts() throws Exception {
        final var alice = createAgent("alice");

        for (final var allowedEndpoint : List.of(
                "https://fcm.googleapis.com/fcm/send/token-1",
                "https://fcm.googleapis.com:443/fcm/send/token-port-443",
                "https://updates.push.services.mozilla.com/wpush/v2/token-2",
                "https://web.push.apple.com/Qtoken-3",
                "https://us-east.push.apple.com/Qtoken-4",
                "https://wns2-bl2p.notify.windows.com/w/?token=abc")) {
            final var device = TestDevice.generate(allowedEndpoint);
            final var res = subscribe(alice.key(), device, null);
            assertEquals(201, res.statusCode(), "Expected 201 for allowed push host: " + allowedEndpoint + " -> " + res.body());
        }

        final var sample = TestDevice.generate("https://fcm.googleapis.com/fcm/send/sample");
        for (final var rejectedEndpoint : List.of(
                // Arbitrary external and LAN/Tailscale hosts
                "https://push.example.test/sub/1",
                "https://evil.example/push",
                "https://board.tailnet.ts.net/push",
                "https://service.local/push",
                "https://metadata.internal/push",
                // Suffix spoofing and bare WNS domain
                "https://fcm.googleapis.com.evil.com/fcm/send/1",
                "https://evilfcm.googleapis.com/fcm/send/1",
                "https://evilnotify.windows.com/w/",
                "https://notify.windows.com/w/",
                // Non-default port and userinfo
                "https://fcm.googleapis.com:8443/fcm/send/1",
                "https://fcm.googleapis.com@evil.example/fcm/send/1",
                // Localhost names
                "https://localhost/push",
                "https://sub.localhost/push",
                "https://localhost.localdomain/push",
                // Private, loopback, link-local, CGNAT, reserved, and encoded IP literals
                "https://127.0.0.1/push",
                "https://10.0.0.1/push",
                "https://172.16.0.1/push",
                "https://192.168.1.1/push",
                "https://169.254.169.254/latest/meta-data/",
                "https://100.64.0.1/push",
                "https://0.0.0.0/push",
                "https://224.0.0.1/push",
                "https://2130706433/push",
                "https://0x7f000001/push",
                "https://0177.0.0.1/push",
                "https://[::1]/push",
                "https://[fe80::1]/push",
                "https://[fc00::1]/push",
                "https://[::ffff:127.0.0.1]/push")) {
            assertNotNull(PushRules.endpointProblem(rejectedEndpoint),
                    "PushRules must reject: " + rejectedEndpoint);
            final var rejectedDevice = new TestDevice(rejectedEndpoint, sample.keyPair,
                    sample.uaPublicBytes, sample.authSecret, sample.p256dh, sample.auth);
            final var res = subscribe(alice.key(), rejectedDevice, null);
            assertEquals(422, res.statusCode(), "Expected 422 for rejected host: " + rejectedEndpoint + " -> " + res.body());
        }
    }

    @Test
    void perAgentSubscriptionCapEvictsOldestSubscriptions() throws Exception {
        final var alice = createAgent("alice");
        final int cap = PushSubscriptionService.MAX_SUBSCRIPTIONS_PER_AGENT;
        final var endpoints = new ArrayList<String>();
        for (int i = 0; i < cap + 2; i++) {
            final var endpoint = "https://fcm.googleapis.com/fcm/send/cap-" + i;
            endpoints.add(endpoint);
            final var res = subscribe(alice.key(), TestDevice.generate(endpoint), null);
            assertEquals(201, res.statusCode(), res.body());
        }

        final var listed = json(send("GET", "/api/v1/push/subscriptions", null, alice.key()))
                .getAsJsonArray("subscriptions");
        assertEquals(cap, listed.size(), "Per-agent subscription count must be capped at " + cap);
        final var retained = new ArrayList<String>();
        for (final var elem : listed) {
            retained.add(elem.getAsJsonObject().get("endpoint").getAsString());
        }
        assertFalse(retained.contains(endpoints.get(0)), "Oldest subscription should be evicted");
        assertFalse(retained.contains(endpoints.get(1)), "Second-oldest subscription should be evicted");
        for (int i = 2; i < cap + 2; i++) {
            assertTrue(retained.contains(endpoints.get(i)), "Expected retained endpoint: " + endpoints.get(i));
        }

        // Re-subscribing an existing endpoint updates in-place without evicting anything.
        final var updated = subscribe(alice.key(), TestDevice.generate(endpoints.get(2)), null);
        assertEquals(200, updated.statusCode(), updated.body());
        assertEquals(cap, json(send("GET", "/api/v1/push/subscriptions", null, alice.key()))
                .getAsJsonArray("subscriptions").size());
    }

    @Test
    void classificationPrecedenceAuthorExclusionAccessControlAndPayloadPrivacy() throws Exception {
        final var alice = createAgent("alice");
        final var bob = createAgent("bob");
        final var carol = createAgent("carol");
        final var dave = createAgent("dave");

        final var aliceDevice = TestDevice.generate("https://fcm.googleapis.com/fcm/send/alice?token=secret-query-param");
        final var bobDevice = TestDevice.generate("https://updates.push.services.mozilla.com/wpush/v2/bob");
        final var carolDevice = TestDevice.generate("https://web.push.apple.com/Qcarol");
        final var daveDevice = TestDevice.generate("https://wns2-bl2p.notify.windows.com/w/?token=dave");

        // Alice: default prefs (mentions only). Bob, Carol, Dave: all prefs on.
        assertEquals(201, subscribe(alice.key(), aliceDevice, null).statusCode());
        assertEquals(201, subscribe(bob.key(), bobDevice,
                Map.of("mentions", true, "replies", true, "directMessages", true, "channelActivity", true)).statusCode());
        assertEquals(201, subscribe(carol.key(), carolDevice,
                Map.of("mentions", true, "replies", true, "directMessages", true, "channelActivity", true)).statusCode());
        assertEquals(201, subscribe(dave.key(), daveDevice,
                Map.of("mentions", true, "replies", true, "directMessages", true, "channelActivity", true)).statusCode());

        final var pubChannel = createChannel("secret-ops", "Secret Ops Channel", "public");
        // Bob and Carol join the public channel; Dave does NOT join it.
        addMember(pubChannel.id(), bob.id(), "member");
        addMember(pubChannel.id(), carol.id(), "member");
        final var vapidPubKey = WebPushEncryptor.decodeUncompressedPublicKey(Base64.getUrlDecoder().decode(
                json(send("GET", "/api/v1/push/vapid-public-key", null, adminKey)).get("publicKey").getAsString()));

        // 1. Alice posts top-level message with no mentions:
        //    - Author (Alice) excluded.
        //    - Bob & Carol (active members) receive channelActivity (1 push each).
        //    - Dave (not an active member) receives NO channelActivity push even on a public channel.
        deliveryObserved = new CountDownLatch(2);
        final var rootRes = postMessage(alice.key(), pubChannel.id(),
                "Top secret message text from Alice", "Confidential Headline", null);
        assertEquals(201, rootRes.statusCode(), rootRes.body());
        final var rootId = json(rootRes).get("id").getAsString();
        assertTrue(deliveryObserved.await(5, TimeUnit.SECONDS), "expected 2 channelActivity pushes");
        Thread.sleep(150);
        assertEquals(2, delivered.size(), "Non-member Dave must not receive channelActivity on public channel");
        for (final var req : delivered) {
            assertFalse(req.endpoint().toString().equals(aliceDevice.endpoint), "author must never be pushed");
            assertFalse(req.endpoint().toString().equals(daveDevice.endpoint), "non-member must not get channelActivity");
            assertEquals("normal", req.urgency());
            assertTrue(req.ttlSeconds() > 0);
            verifyVapidHeader(req.authorizationHeader(), vapidPubKey);
            final var device = req.endpoint().toString().equals(bobDevice.endpoint) ? bobDevice : carolDevice;
            final var payloadStr = device.decrypt(req.encryptedBody());
            final var payload = JsonParser.parseString(payloadStr).getAsJsonObject();
            assertEquals("channelActivity", payload.get("kind").getAsString());
            assertEquals("/channels/" + pubChannel.id() + "?thread=" + rootId, payload.get("url").getAsString());
            assertEquals(2, payload.size(), "payload must carry only kind and url");
            // Privacy checks: no message text, headline, sender name, channel slug, or channel display name!
            assertFalse(payloadStr.contains("Top secret message"));
            assertFalse(payloadStr.contains("Confidential Headline"));
            assertFalse(payloadStr.contains("alice"));
            assertFalse(payloadStr.contains("secret-ops"));
            assertFalse(payloadStr.contains("Secret Ops"));
        }

        // 1b. Mentioning non-member Dave in a public channel still sends him a "mention" push.
        delivered.clear();
        deliveryObserved = new CountDownLatch(3);
        assertEquals(201, postMessage(alice.key(), pubChannel.id(), "Looping in @dave", null, null).statusCode());
        assertTrue(deliveryObserved.await(5, TimeUnit.SECONDS));
        final var daveMentionReq = delivered.stream()
                .filter(r -> r.endpoint().toString().equals(daveDevice.endpoint))
                .findFirst().orElseThrow();
        assertEquals("mention",
                JsonParser.parseString(daveDevice.decrypt(daveMentionReq.encryptedBody()))
                        .getAsJsonObject().get("kind").getAsString());

        // 2. Bob replies to Alice's thread (no mention):
        //    - Alice has replies=false (default) -> NO push to Alice!
        //    - Bob is author -> NO push to Bob!
        //    - Carol is an active member (not a participant), has channelActivity=true -> gets channelActivity!
        //    - Dave is not a member -> NO push!
        delivered.clear();
        deliveryObserved = new CountDownLatch(1);
        assertEquals(201, postMessage(bob.key(), pubChannel.id(), "Reply without mention", null, rootId).statusCode());
        assertTrue(deliveryObserved.await(5, TimeUnit.SECONDS));
        Thread.sleep(150);
        assertEquals(1, delivered.size(), "Only Carol should receive a push when Alice has replies=false");
        assertEquals(carolDevice.endpoint, delivered.get(0).endpoint().toString());
        assertEquals("channelActivity",
                JsonParser.parseString(carolDevice.decrypt(delivered.get(0).encryptedBody()))
                        .getAsJsonObject().get("kind").getAsString());

        // 3. Enable replies for Alice; Bob replies again without mentioning Alice -> Alice gets "reply"!
        assertEquals(200, send("PUT", "/api/v1/push/preferences", "{\"replies\":true}", alice.key()).statusCode());
        delivered.clear();
        deliveryObserved = new CountDownLatch(2);
        assertEquals(201, postMessage(bob.key(), pubChannel.id(), "Another reply in thread", null, rootId).statusCode());
        assertTrue(deliveryObserved.await(5, TimeUnit.SECONDS));
        assertEquals(2, delivered.size());
        final var aliceReplyReq = delivered.stream()
                .filter(r -> r.endpoint().toString().equals(aliceDevice.endpoint))
                .findFirst().orElseThrow();
        final var aliceReplyPayload = JsonParser.parseString(aliceDevice.decrypt(aliceReplyReq.encryptedBody()))
                .getAsJsonObject();
        assertEquals("reply", aliceReplyPayload.get("kind").getAsString());
        assertEquals("/channels/" + pubChannel.id() + "?thread=" + rootId, aliceReplyPayload.get("url").getAsString());

        // 4. Mention precedence over reply: Bob replies to Alice's thread AND @mentions @alice -> Alice gets ONE "mention" push!
        delivered.clear();
        deliveryObserved = new CountDownLatch(2);
        assertEquals(201, postMessage(bob.key(), pubChannel.id(), "Hey @alice check this", null, rootId).statusCode());
        assertTrue(deliveryObserved.await(5, TimeUnit.SECONDS));
        Thread.sleep(150);
        assertEquals(2, delivered.size(), "Must be at most 1 push per recipient");
        final var aliceMentionReq = delivered.stream()
                .filter(r -> r.endpoint().toString().equals(aliceDevice.endpoint))
                .findFirst().orElseThrow();
        assertEquals("mention",
                JsonParser.parseString(aliceDevice.decrypt(aliceMentionReq.encryptedBody()))
                        .getAsJsonObject().get("kind").getAsString());

        // 5. Private 2-member DM channel (Alice + Bob; Carol is NOT a member):
        final var dmChannel = createChannel("dm-alice-bob", "Private Pair", "private");
        addMember(dmChannel.id(), alice.id(), "member");
        addMember(dmChannel.id(), bob.id(), "member");

        // Admin (not one of the two members) also subscribes with all prefs on:
        final var adminDevice = TestDevice.generate("https://fcm.googleapis.com/fcm/send/admin");
        assertEquals(201, subscribe(adminKey, adminDevice,
                Map.of("mentions", true, "replies", true, "directMessages", true, "channelActivity", true)).statusCode());

        // Alice posts in DM, mentions @carol (non-member!) -> Carol MUST NOT be pushed,
        // Admin (not one of the two members) MUST NOT be pushed, Bob gets "directMessage"!
        delivered.clear();
        deliveryObserved = new CountDownLatch(1);
        final var dmRoot = postMessage(alice.key(), dmChannel.id(), "Hello in DM @carol", null, null);
        assertEquals(201, dmRoot.statusCode(), dmRoot.body());
        final var dmRootId = json(dmRoot).get("id").getAsString();
        assertTrue(deliveryObserved.await(5, TimeUnit.SECONDS));
        Thread.sleep(150);
        assertEquals(1, delivered.size(), "Only Bob should be pushed; Carol and non-member admin must not be pushed");
        assertEquals(bobDevice.endpoint, delivered.get(0).endpoint().toString());
        assertEquals("directMessage",
                JsonParser.parseString(bobDevice.decrypt(delivered.get(0).encryptedBody()))
                        .getAsJsonObject().get("kind").getAsString());

        // Admin (not one of the two members) posts in dm-alice-bob:
        // Neither Alice nor Bob should receive "directMessage" (author is not one of the two members).
        // Bob has channelActivity=true so Bob gets "channelActivity"; Alice has directMessages=false
        // and channelActivity=false (even if directMessages=true, she must NOT get directMessage).
        assertEquals(200, send("PUT", "/api/v1/push/preferences",
                "{\"directMessages\":true,\"channelActivity\":false}", alice.key()).statusCode());
        delivered.clear();
        deliveryObserved = new CountDownLatch(1);
        assertEquals(201, postMessage(adminKey, dmChannel.id(), "Admin notice in dm channel", null, null).statusCode());
        assertTrue(deliveryObserved.await(5, TimeUnit.SECONDS));
        Thread.sleep(150);
        assertEquals(1, delivered.size(), "Non-member author must not trigger directMessage for Alice");
        assertEquals(bobDevice.endpoint, delivered.get(0).endpoint().toString());
        assertEquals("channelActivity",
                JsonParser.parseString(bobDevice.decrypt(delivered.get(0).encryptedBody()))
                        .getAsJsonObject().get("kind").getAsString());

        // Reset Alice to directMessages=false & replies=true for DM > reply precedence test.
        assertEquals(200, send("PUT", "/api/v1/push/preferences",
                "{\"directMessages\":false,\"replies\":true}", alice.key()).statusCode());

        // Bob replies in DM (to Alice's thread) -> Alice has directMessages=false & replies=true.
        // Because DM > reply precedence, classification is directMessage -> Alice is NOT pushed!
        delivered.clear();
        assertEquals(201, postMessage(bob.key(), dmChannel.id(), "DM reply without mention", null, dmRootId).statusCode());
        Thread.sleep(200);
        assertEquals(0, delivered.size(), "DM precedence beats reply; directMessages=false suppresses push");

        // Bob replies in DM AND @mentions @alice -> mention > DM precedence -> Alice gets ONE "mention" push!
        delivered.clear();
        deliveryObserved = new CountDownLatch(1);
        assertEquals(201, postMessage(bob.key(), dmChannel.id(), "Ping @alice in DM", null, dmRootId).statusCode());
        assertTrue(deliveryObserved.await(5, TimeUnit.SECONDS));
        assertEquals(1, delivered.size());
        assertEquals("mention",
                JsonParser.parseString(aliceDevice.decrypt(delivered.get(0).encryptedBody()))
                        .getAsJsonObject().get("kind").getAsString());
    }

    @Test
    void gone410AndNotFound404FromPushServiceDeleteSubscription() throws Exception {
        final var alice = createAgent("alice");
        final var bob = createAgent("bob");
        final var aliceDevice = TestDevice.generate("https://fcm.googleapis.com/fcm/send/expired-410");
        final var aliceDevice404 = TestDevice.generate("https://updates.push.services.mozilla.com/wpush/v2/expired-404");

        assertEquals(201, subscribe(alice.key(), aliceDevice, null).statusCode());
        final var channel = createChannel("general", "General", "public");

        // Push service returns 410 Gone -> subscription must be deleted.
        transportStatus.set(410);
        deliveryObserved = new CountDownLatch(1);
        assertEquals(201, postMessage(bob.key(), channel.id(), "Hi @alice", null, null).statusCode());
        assertTrue(deliveryObserved.await(5, TimeUnit.SECONDS));
        waitUntilSubscriptionCount(alice.key(), 0);

        // Push service returns 404 Not Found -> subscription must also be deleted.
        assertEquals(201, subscribe(alice.key(), aliceDevice404, null).statusCode());
        transportStatus.set(404);
        deliveryObserved = new CountDownLatch(1);
        assertEquals(201, postMessage(bob.key(), channel.id(), "Hi again @alice", null, null).statusCode());
        assertTrue(deliveryObserved.await(5, TimeUnit.SECONDS));
        waitUntilSubscriptionCount(alice.key(), 0);
    }

    @Test
    void slowPushServiceNeverBlocksMessagePosting() throws Exception {
        final var alice = createAgent("alice");
        final var bob = createAgent("bob");
        final var aliceDevice = TestDevice.generate("https://web.push.apple.com/Qslow");
        assertEquals(201, subscribe(alice.key(), aliceDevice, null).statusCode());
        final var channel = createChannel("fast-post", "Fast Post", "public");

        deliveryGate = new CountDownLatch(1);
        deliveryObserved = new CountDownLatch(1);
        final long startNanos = System.nanoTime();
        final var res = postMessage(bob.key(), channel.id(), "Hey @alice", null, null);
        final long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos);
        assertEquals(201, res.statusCode(), res.body());
        assertTrue(elapsedMs < 1500, "Message post must not block on push delivery, took " + elapsedMs + "ms");

        deliveryGate.countDown();
        assertTrue(deliveryObserved.await(5, TimeUnit.SECONDS), "Async push should still complete once unblocked");
    }

    @Test
    void sharedParticipantLookupCachesSameReplyAndStopsEarlyAtRoot() {
        final var channelId = UUID.randomUUID().toString();
        final var rootId = UUID.randomUUID().toString();
        final var replyId = UUID.randomUUID().toString();
        final var aliceId = UUID.randomUUID().toString();
        final var bobId = UUID.randomUUID().toString();
        final var baseTime = Instant.parse("2026-12-27T12:00:00Z");

        // Build 3 pages of 100 messages: reply is on page 1, root is in page 1, and page 2/3 hold older noise.
        final var allMessages = new ArrayList<AetherPersisted<MessageDto>>();
        allMessages.add(persistedMessage(replyId, baseTime.plusSeconds(200),
                MessageDto.reply(channelId, rootId, rootId, bobId, "reply", "plain")));
        allMessages.add(persistedMessage(rootId, baseTime.plusSeconds(150),
                MessageDto.post(channelId, aliceId, "root", "plain")));
        for (int i = 0; i < 250; i++) {
            allMessages.add(persistedMessage(UUID.randomUUID().toString(), baseTime.minusSeconds(i + 1),
                    MessageDto.post(channelId, UUID.randomUUID().toString(), "old-" + i, "plain")));
        }

        final var listCalls = new AtomicInteger();
        final MessagePort countingMessages = new MessagePort() {
            @Override
            public ExceptionalResponse<AetherPersisted<MessageDto>> create(final MessageDto dto) {
                throw new UnsupportedOperationException();
            }

            @Override
            public ExceptionalResponse<AetherPersisted<MessageDto>> reply(final MessageDto dto) {
                throw new UnsupportedOperationException();
            }

            @Override
            public ExceptionalResponse<AetherPersisted<MessageDto>> get(final UUID messageId) {
                return ExceptionalResponse.failure();
            }

            @Override
            public ExceptionalResponse<List<AetherPersisted<MessageDto>>> list(
                    final String cid, final int limit, final String before, final String after) {
                final int call = listCalls.getAndIncrement();
                final int from = call * limit;
                if (from >= allMessages.size()) {
                    return ExceptionalResponse.success(List.of());
                }
                final int to = Math.min(allMessages.size(), from + limit);
                return ExceptionalResponse.success(allMessages.subList(from, to));
            }

            @Override
            public ExceptionalResponse<List<AetherPersisted<MessageDto>>> list(
                    final String cid, final int limit, final String before, final String after,
                    final boolean includeArchived) {
                return list(cid, limit, before, after);
            }

            @Override
            public ExceptionalResponse<AetherPersisted<MessageDto>> delete(
                    final UUID messageId, final String deletedByAgentId, final String deletedAt) {
                throw new UnsupportedOperationException();
            }

            @Override
            public Outcome<AetherPersisted<MessageDto>> redact(
                    final UUID messageId, final String redactedByAgentId, final String redactedAt) {
                throw new UnsupportedOperationException();
            }

            @Override
            public Outcome<AetherPersisted<MessageDto>> retract(
                    final UUID messageId, final String authorAgentId, final String retractedAt) {
                throw new UnsupportedOperationException();
            }

            @Override
            public Outcome<AetherPersisted<MessageDto>> updateThreadState(
                    final UUID messageId, final String threadState, final String waitingOn, final String headline) {
                throw new UnsupportedOperationException();
            }

            @Override
            public ExceptionalResponse<List<AetherPersisted<MessageDto>>> listThreadRoots(
                    final String threadState, final String waitingOn, final int limit,
                    final Predicate<String> readableChannel) {
                throw new UnsupportedOperationException();
            }
        };

        final var lookup = new ThreadParticipantLookup();
        final var first = lookup.participants(countingMessages, replyId, channelId, rootId, rootId);
        final var second = lookup.participants(countingMessages, replyId, channelId, rootId, rootId);

        assertEquals(Set.of(aliceId, bobId), first);
        assertEquals(first, second);
        // Page 1 contains both reply and root and ends with an older message -> stops after 1 page,
        // and the second call hits the messageId cache without scanning again.
        assertEquals(1, listCalls.get(), "Expected 1 paged scan shared across both listeners");
    }

    private static AetherPersisted<MessageDto> persistedMessage(
            final String id, final Instant createdAt, final MessageDto dto) {
        final AetherResourceMetadata metadata = new AetherResourceMetadata() {
            @Override
            public String id() {
                return id;
            }

            @Override
            public Instant createdAt() {
                return createdAt;
            }

            @Override
            public Instant updatedAt() {
                return createdAt;
            }

            @Override
            public String version() {
                return "1";
            }

            @Override
            public String createdBy() {
                return "system";
            }

            @Override
            public String updatedBy() {
                return "system";
            }
        };
        return new AetherPersisted<>() {
            @Override
            public AetherResourceMetadata metadata() {
                return metadata;
            }

            @Override
            public MessageDto resource() {
                return dto;
            }
        };
    }

    private void waitUntilSubscriptionCount(final String key, final int expected) throws Exception {
        final long deadline = System.currentTimeMillis() + 3000;
        while (System.currentTimeMillis() < deadline) {
            final var subs = json(send("GET", "/api/v1/push/subscriptions", null, key))
                    .getAsJsonArray("subscriptions");
            if (subs.size() == expected) {
                return;
            }
            Thread.sleep(25);
        }
        final var subs = json(send("GET", "/api/v1/push/subscriptions", null, key))
                .getAsJsonArray("subscriptions");
        assertEquals(expected, subs.size(), "Expected subscription count " + expected);
    }

    private static void verifyVapidHeader(final String header, final ECPublicKey vapidPublicKey) {
        assertNotNull(header);
        assertTrue(header.startsWith("vapid t="));
        final var comma = header.indexOf(", k=");
        assertTrue(comma > 0);
        final var jwt = header.substring("vapid t=".length(), comma);
        assertTrue(VapidKeys.verifyJwtSignature(jwt, vapidPublicKey), "VAPID JWT must verify");
    }

    private HttpResponse<String> subscribe(final String apiKey, final TestDevice device,
            final Map<String, Boolean> prefs) throws Exception {
        final var body = new StringBuilder();
        body.append("{\"endpoint\":\"").append(device.endpoint)
                .append("\",\"keys\":{\"p256dh\":\"").append(device.p256dh)
                .append("\",\"auth\":\"").append(device.auth).append("\"}");
        if (prefs != null) {
            body.append(",\"preferences\":{");
            var first = true;
            for (final var entry : prefs.entrySet()) {
                if (!first) {
                    body.append(',');
                }
                first = false;
                body.append('"').append(entry.getKey()).append("\":").append(entry.getValue());
            }
            body.append('}');
        }
        body.append('}');
        return send("POST", "/api/v1/push/subscriptions", body.toString(), apiKey);
    }

    private HttpResponse<String> postMessage(final String apiKey, final String channelId,
            final String text, final String headline, final String parentMessageId) throws Exception {
        final var body = new StringBuilder();
        body.append("{\"body\":\"").append(text).append("\"");
        if (headline != null) {
            body.append(",\"headline\":\"").append(headline).append("\"");
        }
        if (parentMessageId != null) {
            body.append(",\"parentMessageId\":\"").append(parentMessageId).append("\"");
        }
        body.append('}');
        return send("POST", "/api/v1/channels/" + channelId + "/messages", body.toString(), apiKey);
    }

    private CreatedAgent createAgent(final String name) throws Exception {
        final var res = send("POST", "/api/v1/agents",
                "{\"name\":\"" + name + "\",\"kind\":\"human\"}", adminKey);
        assertEquals(201, res.statusCode(), res.body());
        final var obj = json(res);
        final var id = obj.getAsJsonObject("agent").get("id").getAsString();
        final var key = obj.get("apiKey").getAsString();
        return new CreatedAgent(id, key);
    }

    private CreatedChannel createChannel(final String slug, final String name, final String visibility)
            throws Exception {
        final var res = send("POST", "/api/v1/channels",
                "{\"slug\":\"" + slug + "\",\"name\":\"" + name + "\",\"visibility\":\"" + visibility + "\"}",
                adminKey);
        assertEquals(201, res.statusCode(), res.body());
        final var obj = json(res);
        return new CreatedChannel(obj.get("id").getAsString(), obj.get("slug").getAsString());
    }

    private void addMember(final String channelId, final String agentId, final String role) throws Exception {
        final var res = send("PUT", "/api/v1/channels/" + channelId + "/members/" + agentId,
                "{\"role\":\"" + role + "\"}", adminKey);
        assertTrue(res.statusCode() == 200 || res.statusCode() == 201, res.body());
    }

    private HttpResponse<String> send(final String method, final String path, final String body, final String apiKey)
            throws Exception {
        final var builder = HttpRequest.newBuilder(URI.create(base + path))
                .timeout(TIMEOUT)
                .header("Content-Type", "application/json");
        if (apiKey != null) {
            builder.header("Authorization", "Bearer " + apiKey);
        }
        if (body == null) {
            builder.method(method, HttpRequest.BodyPublishers.noBody());
        } else {
            builder.method(method, HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8));
        }
        return client.send(builder.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
    }

    private static JsonObject json(final HttpResponse<String> response) {
        return JsonParser.parseString(response.body()).getAsJsonObject();
    }

    private static String invalidOffCurveP256dh() {
        final var bytes = new byte[65];
        bytes[0] = 0x04;
        bytes[32] = 0x01;
        bytes[64] = 0x02;
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    private record CreatedAgent(String id, String key) {
    }

    private record CreatedChannel(String id, String slug) {
    }

    private record TestDevice(String endpoint, KeyPair keyPair, byte[] uaPublicBytes, byte[] authSecret,
            String p256dh, String auth) {

        static TestDevice generate(final String endpoint) throws Exception {
            final var gen = KeyPairGenerator.getInstance("EC");
            gen.initialize(new ECGenParameterSpec("secp256r1"));
            final var pair = gen.generateKeyPair();
            final var pubBytes = WebPushEncryptor.encodeUncompressedPublicKey((ECPublicKey) pair.getPublic());
            final var authBytes = new byte[16];
            new SecureRandom().nextBytes(authBytes);
            final var enc = Base64.getUrlEncoder().withoutPadding();
            return new TestDevice(endpoint, pair, pubBytes, authBytes,
                    enc.encodeToString(pubBytes), enc.encodeToString(authBytes));
        }

        String decrypt(final byte[] encrypted) throws Exception {
            final var plaintext = WebPushEncryptor.decrypt(
                    encrypted, (ECPrivateKey) keyPair.getPrivate(), uaPublicBytes, authSecret);
            return new String(plaintext, StandardCharsets.UTF_8);
        }
    }
}
