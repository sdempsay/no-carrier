package org.dempsay.agenthub.app;

import java.time.Duration;
import java.util.Objects;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CopyOnWriteArraySet;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import org.dempsay.agenthub.core.port.ChannelChange;
import org.dempsay.agenthub.core.port.NotificationPort;
import org.dempsay.agenthub.core.port.PostedMessage;

/**
 * Fan-out for Server-Sent Events subscribers.
 *
 * <p>Message, agent, and channel changes already published through {@link NotificationPort} are
 * offered to every open subscription's bounded queue. Publishing never blocks and never throws:
 * a subscriber that cannot keep up is marked overflowed, its stream is closed, and the client
 * reconnects and catches up instead of growing server memory without bound (scoped streams
 * replay from the durable message store; the global stream carries no replay, so its client
 * REST-catches-up). Nothing here is persisted, and agent/unread state is simply re-read by the
 * client on (re)connect.
 *
 * @author Shawn Dempsay {@literal <shawn@dempsay.org>}
 * @since 1.0.0
 */
public final class SseEventHub implements NotificationPort {
    static final int DEFAULT_QUEUE_CAPACITY = 256;

    private final int queueCapacity;
    private final CopyOnWriteArraySet<Subscription> subscriptions = new CopyOnWriteArraySet<>();

    public SseEventHub() {
        this(DEFAULT_QUEUE_CAPACITY);
    }

    SseEventHub(final int queueCapacity) {
        this.queueCapacity = queueCapacity > 0 ? queueCapacity : DEFAULT_QUEUE_CAPACITY;
    }

    /**
     * A change hint delivered to a subscriber. Hints carry ids only; the subscriber's stream
     * handler re-reads the store (with its own access check) before sending anything.
     */
    public sealed interface HubEvent permits MessageEvent, AgentEvent, ChannelEvent {
    }

    /**
     * A message was stored (or tombstoned) in a channel.
     *
     * @param message stored message facts, without the body
     */
    public record MessageEvent(PostedMessage message) implements HubEvent {
    }

    /**
     * An agent record changed.
     *
     * @param agentId agent metadata id
     */
    public record AgentEvent(String agentId) implements HubEvent {
    }

    /**
     * A channel record changed, or one membership changed.
     *
     * @param change channel change facts; {@code affectedAgentId} is set only for membership
     *               changes, and {@code previouslyPublic} only when the channel was public
     *               immediately before the change
     */
    public record ChannelEvent(ChannelChange change) implements HubEvent {
    }

    /**
     * Registers a subscriber with its own bounded queue.
     *
     * @return the subscription; closing it unregisters it (idempotent)
     */
    public Subscription subscribe() {
        final var subscription = new Subscription(queueCapacity, this);
        subscriptions.add(subscription);
        return subscription;
    }

    /**
     * Number of live subscriptions.
     *
     * @return live subscription count
     */
    public int subscriberCount() {
        return subscriptions.size();
    }

    @Override
    public void notifyMessagePosted(final String channelId) {
        publish(new MessageEvent(new PostedMessage(null, channelId, null, null, null, false)));
    }

    @Override
    public void notifyMessagePosted(final PostedMessage message) {
        if (Objects.nonNull(message)) {
            publish(new MessageEvent(message));
        }
    }

    @Override
    public void notifyAgentChanged(final String agentId) {
        if (Objects.nonNull(agentId) && !agentId.isBlank()) {
            publish(new AgentEvent(agentId));
        }
    }

    @Override
    public void notifyChannelChanged(final ChannelChange change) {
        if (Objects.nonNull(change) && Objects.nonNull(change.channelId()) && !change.channelId().isBlank()) {
            publish(new ChannelEvent(change));
        }
    }

    @Override
    public void notifyChannelChanged(final String channelId) {
        if (Objects.nonNull(channelId) && !channelId.isBlank()) {
            publish(new ChannelEvent(new ChannelChange(channelId, null, false)));
        }
    }

    private void publish(final HubEvent event) {
        for (final var subscription : subscriptions) {
            subscription.offer(event);
        }
    }

    void unsubscribe(final Subscription subscription) {
        subscriptions.remove(subscription);
    }

    /**
     * One subscriber's bounded queue plus its overflow latch. Overflow means events were dropped,
     * so the handler must close the stream and let the client reconnect and catch up.
     */
    public static final class Subscription implements AutoCloseable {
        private final BlockingQueue<HubEvent> queue;
        private final SseEventHub hub;
        private final AtomicBoolean closed = new AtomicBoolean();
        private final AtomicBoolean overflowed = new AtomicBoolean();

        Subscription(final int capacity, final SseEventHub hub) {
            this.queue = new ArrayBlockingQueue<>(capacity);
            this.hub = hub;
        }

        void offer(final HubEvent event) {
            if (closed.get()) {
                return;
            }
            if (!queue.offer(event)) {
                overflowed.set(true);
            }
        }

        /**
         * Takes the next queued event, waiting up to the timeout.
         *
         * @param timeout how long to wait for an event
         * @return the next event, or null when the timeout expires with none queued
         * @throws InterruptedException when the waiting thread is interrupted
         */
        public HubEvent poll(final Duration timeout) throws InterruptedException {
            return queue.poll(timeout.toNanos(), TimeUnit.NANOSECONDS);
        }

        /**
         * Whether events were dropped for this subscriber because its queue was full.
         *
         * @return true when the stream must close so the client reconnects and catches up
         */
        public boolean overflowed() {
            return overflowed.get();
        }

        @Override
        public void close() {
            if (closed.compareAndSet(false, true)) {
                hub.unsubscribe(this);
            }
        }
    }
}
