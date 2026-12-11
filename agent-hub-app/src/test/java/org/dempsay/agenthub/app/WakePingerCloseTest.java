package org.dempsay.agenthub.app;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.InetSocketAddress;
import java.time.Duration;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import com.sun.net.httpserver.HttpServer;

import org.dempsay.agenthub.core.port.ChannelAccessPort;
import org.dempsay.agenthub.core.port.WakeCredentials;
import org.dempsay.agenthub.core.port.WakeMigrationReport;
import org.dempsay.agenthub.core.port.WakeSettingsPort;
import org.dempsay.agenthub.core.port.WakeSettingsUpdate;
import org.dempsay.agenthub.core.port.WakeSettingsView;
import org.dempsay.utils.exceptional.api.ExceptionalResponse;
import org.junit.jupiter.api.Test;

/**
 * {@link WakePinger#close()} against a peer that accepts a ping and never answers.
 * Shutdown is best-effort (pings are not retried), so close must give up on the
 * in-flight exchange instead of waiting out the request timeout. The ping runs on
 * its own thread, as an administrator test ping does on a request-handler thread,
 * so closing the scheduler cannot interrupt it.
 *
 * @author Shawn Dempsay {@literal <shawn@dempsay.org>}
 */
class WakePingerCloseTest {

    @Test
    void closeReturnsPromptlyWhenAPingIsInFlightToAnUnresponsivePeer() throws Exception {
        final var requestArrived = new CountDownLatch(1);
        final var releaseStub = new CountDownLatch(1);
        final var stub = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        stub.createContext("/wake", exchange -> {
            try {
                exchange.getRequestBody().readAllBytes();
                requestArrived.countDown();
                releaseStub.await();
            } catch (final InterruptedException e) {
                Thread.currentThread().interrupt();
            } finally {
                exchange.close();
            }
        });
        stub.start();
        final var pinger = new WakePinger();
        try {
            final var url = "http://127.0.0.1:" + stub.getAddress().getPort() + "/wake";
            pinger.attach(settingsReturning(url), allowWake());
            final var agentId = UUID.randomUUID().toString();
            final var pingThread = Thread.ofPlatform().daemon()
                    .start(() -> pinger.sendNow(agentId));
            assertTrue(requestArrived.await(2, TimeUnit.SECONDS), "the ping never reached the stub");

            final var started = System.nanoTime();
            assertTimeoutPreemptively(Duration.ofSeconds(3), pinger::close,
                    "close() must not wait out the 5s request timeout for a stuck ping");
            final var elapsedMillis = (System.nanoTime() - started) / 1_000_000L;
            assertTrue(elapsedMillis < 3_000, "close() took " + elapsedMillis + "ms with a ping in flight");

            assertTimeoutPreemptively(Duration.ofSeconds(1), pinger::close, "close() must be safe to repeat");
            pingThread.join(2_000);
            assertFalse(pingThread.isAlive(), "the in-flight ping must be released by close()");
        } finally {
            releaseStub.countDown();
            pinger.close();
            stub.stop(0);
        }
    }

    @Test
    void interruptedCloseStillForcesShutdownAndRestoresTheInterruptFlag() throws Exception {
        final var requestArrived = new CountDownLatch(1);
        final var releaseStub = new CountDownLatch(1);
        final var stub = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        stub.createContext("/wake", exchange -> {
            try {
                exchange.getRequestBody().readAllBytes();
                requestArrived.countDown();
                releaseStub.await();
            } catch (final InterruptedException e) {
                Thread.currentThread().interrupt();
            } finally {
                exchange.close();
            }
        });
        stub.start();
        final var pinger = new WakePinger();
        Thread closerThread = null;
        try {
            final var url = "http://127.0.0.1:" + stub.getAddress().getPort() + "/wake";
            pinger.attach(settingsReturning(url), allowWake());
            final var agentId = UUID.randomUUID().toString();
            final var pingThread = Thread.ofPlatform().daemon()
                    .start(() -> pinger.sendNow(agentId));
            assertTrue(requestArrived.await(5, TimeUnit.SECONDS), "the ping never reached the stub");

            final var interruptedAfterClose = new AtomicBoolean();
            final var closeReturned = new AtomicBoolean();
            final var started = System.nanoTime();
            closerThread = Thread.ofPlatform().daemon().start(() -> {
                pinger.close();
                interruptedAfterClose.set(Thread.currentThread().isInterrupted());
                closeReturned.set(true);
            });

            // Interrupt only once the closing thread is parked in the grace wait
            // (awaitTermination). The deadline is generous for a loaded machine;
            // an interrupt that lands just before the wait is entered still takes
            // the same interrupted branch when the wait throws immediately.
            final var deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            while (closerThread.isAlive()
                    && closerThread.getState() != Thread.State.TIMED_WAITING
                    && System.nanoTime() < deadline) {
                Thread.sleep(5);
            }
            if (closerThread.isAlive()) {
                closerThread.interrupt();
            }

            closerThread.join(5_000);
            final var elapsedMillis = (System.nanoTime() - started) / 1_000_000L;
            assertFalse(closerThread.isAlive(), "interrupted close() must still return");
            assertTrue(closeReturned.get(), "interrupted close() must still return");
            assertTrue(elapsedMillis < 3_000,
                    "interrupted close() took " + elapsedMillis + "ms, approaching the 5s request timeout");
            assertTrue(interruptedAfterClose.get(),
                    "close() must restore the interrupt flag it consumed while waiting");

            pingThread.join(5_000);
            assertFalse(pingThread.isAlive(),
                    "the interrupted branch must force client shutdown and release the in-flight ping "
                            + "while the stub is still holding it");
        } finally {
            releaseStub.countDown();
            if (closerThread != null) {
                closerThread.interrupt();
            }
            pinger.close();
            stub.stop(0);
        }
    }

    private static WakeSettingsPort settingsReturning(final String url) {
        return new WakeSettingsPort() {
            @Override
            public ExceptionalResponse<WakeSettingsView> view(final UUID agentId) {
                throw new UnsupportedOperationException();
            }

            @Override
            public ExceptionalResponse<WakeSettingsView> replace(final UUID agentId, final String wakeUrl,
                    final String wakeKey, final String wakeHeaderName, final String wakeChannelSlugs) {
                throw new UnsupportedOperationException();
            }

            @Override
            public ExceptionalResponse<WakeSettingsView> replace(final UUID agentId,
                    final WakeSettingsUpdate update) {
                throw new UnsupportedOperationException();
            }

            @Override
            public ExceptionalResponse<WakeSettingsView> replaceChannels(final UUID agentId,
                    final String wakeChannelSlugs) {
                throw new UnsupportedOperationException();
            }

            @Override
            public ExceptionalResponse<WakeSettingsView> clear(final UUID agentId) {
                throw new UnsupportedOperationException();
            }

            @Override
            public int delaySeconds() {
                return 0;
            }

            @Override
            public int effectiveDelaySeconds(final UUID agentId) {
                return 0;
            }

            @Override
            public ExceptionalResponse<Long> nextSeq(final UUID agentId) {
                throw new UnsupportedOperationException();
            }

            @Override
            public ExceptionalResponse<Integer> setDelaySeconds(final int seconds) {
                throw new UnsupportedOperationException();
            }

            @Override
            public Optional<WakeCredentials> credentials(final UUID agentId) {
                return Optional.of(new WakeCredentials(url, "X-Agent-Hub-Wake-Key", "wk-secret"));
            }

            @Override
            public ExceptionalResponse<WakeMigrationReport> migrateChannelKeys() {
                throw new UnsupportedOperationException();
            }

            @Override
            public ExceptionalResponse<Integer> channelRenamed(final String channelId, final String oldSlug) {
                throw new UnsupportedOperationException();
            }
        };
    }

    private static ChannelAccessPort allowWake() {
        return new ChannelAccessPort() {
            @Override
            public boolean canRead(final UUID agentId, final String channelId) {
                return false;
            }

            @Override
            public boolean canPost(final UUID agentId, final String channelId) {
                return false;
            }

            @Override
            public boolean canBeWoken(final UUID agentId, final String channelSlug) {
                return true;
            }
        };
    }
}
