package io.github.srivathsav01.miniqueue.client;

import java.lang.System.Logger;
import java.lang.System.Logger.Level;
import java.time.Duration;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Runs a polling loop that feeds messages from a queue to your {@link MessageHandler}:
 * consume, call the handler, then ack on success or nack (requeue) on failure.
 *
 * <pre>{@code
 * MiniQueueClient client = MiniQueueClient.builder("http://localhost:8080")
 *         .apiKey(System.getenv("MINIQUEUE_API_KEY"))
 *         .build();
 *
 * MiniQueueConsumer consumer = MiniQueueConsumer
 *         .builder(client, "email-queue", message -> sendEmail(message.payload()))
 *         .concurrency(4)
 *         .build()
 *         .start();
 *
 * // ... on application shutdown:
 * consumer.close(); // stops polling, lets in-flight messages finish
 * }</pre>
 *
 * Heartbeats: while a handler runs, the consumer renews the message's lease every third
 * of its length (at least once a second), so a slow handler keeps its message however long
 * it takes, and a crashed process stops renewing and loses it quickly. If the broker
 * answers that the message is no longer ours (the lease ran out and it was redelivered),
 * the handler's thread is interrupted and the message is neither acked nor nacked:
 * another consumer has it now. A heartbeat that fails for any other reason is logged and
 * tried again on the next tick.
 *
 * Polling cost: when the queue is empty, each worker waits longer and longer between
 * polls (minPollInterval doubling up to maxPollInterval), so an idle consumer does not
 * hammer the broker. As soon as a message arrives, the wait resets to the minimum.
 *
 * Shutdown: {@link #close()} stops claiming new messages immediately, wakes sleeping
 * workers, and waits up to shutdownTimeout for messages already being handled, still
 * heartbeating them meanwhile. A message that is claimed but never acked is not lost:
 * the broker redelivers it when its lease runs out.
 */
public final class MiniQueueConsumer implements AutoCloseable {

    // System.Logger is built into the JDK, so the library adds no logging dependency.
    // Applications that use SLF4J/Logback can route it there with an SLF4J bridge.
    private static final Logger log = System.getLogger(MiniQueueConsumer.class.getName());

    /** A heartbeat is due every third of the lease, so two can fail before it runs out. */
    private static final int HEARTBEATS_PER_LEASE = 3;
    private static final long MIN_HEARTBEAT_MILLIS = 1_000;

    private final MiniQueueClient client;
    private final String queue;
    private final MessageHandler handler;
    private final int concurrency;
    private final long minPollMillis;
    private final long maxPollMillis;
    private final Duration shutdownTimeout;
    private final boolean heartbeatEnabled;
    private final Duration maxProcessingTime; // null: no limit

    // Counts down once, on close(). Workers sleep by waiting on it, so close() wakes every
    // sleeping worker instantly, without interrupting threads that are running user code.
    private final CountDownLatch stopSignal = new CountDownLatch(1);
    private final AtomicBoolean started = new AtomicBoolean();
    private volatile ExecutorService workers;
    private volatile ScheduledThreadPoolExecutor heartbeats;

    private MiniQueueConsumer(Builder builder) {
        this.client = builder.client;
        this.queue = builder.queue;
        this.handler = builder.handler;
        this.concurrency = builder.concurrency;
        this.minPollMillis = builder.minPollInterval.toMillis();
        this.maxPollMillis = builder.maxPollInterval.toMillis();
        this.shutdownTimeout = builder.shutdownTimeout;
        this.heartbeatEnabled = builder.heartbeat;
        this.maxProcessingTime = builder.maxProcessingTime;
    }

    /**
     * Every worker thread consumes as the client's identity (its API key, plus its instance id
     * if set). Sharing it between threads is fine: the broker never hands one message to two claims.
     */
    public static Builder builder(MiniQueueClient client, String queue, MessageHandler handler) {
        return new Builder(client, queue, handler);
    }

    /** Starts the worker threads. Can be called only once. Returns this, for chaining. */
    public MiniQueueConsumer start() {
        if (stopSignal.getCount() == 0) {
            throw new IllegalStateException("Consumer has been closed and cannot be restarted");
        }
        if (!started.compareAndSet(false, true)) {
            throw new IllegalStateException("Consumer is already started");
        }
        if (heartbeatEnabled) {
            // One timer for all workers. As many threads as workers, because each worker holds
            // at most one message: a heartbeat stuck on a slow network never delays another's.
            AtomicInteger heartbeatThread = new AtomicInteger();
            ScheduledThreadPoolExecutor timer = new ScheduledThreadPoolExecutor(concurrency, runnable -> {
                Thread thread = new Thread(runnable, "miniqueue-" + queue + "-heartbeat-" + heartbeatThread.incrementAndGet());
                thread.setDaemon(true); // never keeps the JVM alive on its own
                return thread;
            });
            timer.setRemoveOnCancelPolicy(true); // a finished message's timer is dropped at once
            heartbeats = timer;
        }
        AtomicInteger threadNumber = new AtomicInteger();
        workers = Executors.newFixedThreadPool(concurrency, runnable ->
                new Thread(runnable, "miniqueue-" + queue + "-" + threadNumber.incrementAndGet()));
        for (int i = 0; i < concurrency; i++) {
            workers.submit(this::pollLoop);
        }
        log.log(Level.INFO, () -> "Consuming queue '" + queue + "' with " + concurrency + " worker(s)"
                + (heartbeatEnabled ? "" : ", heartbeats off"));
        return this;
    }

    public boolean isRunning() {
        return started.get() && stopSignal.getCount() > 0;
    }

    /** Stops polling and waits for in-flight messages to finish. Safe to call more than once. */
    @Override
    public void close() {
        stopSignal.countDown();
        ExecutorService pool = workers;
        if (pool == null || pool.isShutdown()) {
            return;
        }
        pool.shutdown(); // no new tasks; running loops see the stop signal and exit
        try {
            if (!pool.awaitTermination(shutdownTimeout.toMillis(), TimeUnit.MILLISECONDS)) {
                log.log(Level.WARNING, () -> "Handlers on queue '" + queue + "' did not finish within "
                        + shutdownTimeout + "; interrupting them. Unacked messages will be redelivered.");
                pool.shutdownNow();
            }
        } catch (InterruptedException e) {
            pool.shutdownNow();
            Thread.currentThread().interrupt();
        } finally {
            // Only now: in-flight handlers needed their heartbeats while close() waited for them.
            ScheduledThreadPoolExecutor timer = heartbeats;
            if (timer != null) {
                timer.shutdownNow();
            }
        }
        log.log(Level.INFO, () -> "Stopped consuming queue '" + queue + "'");
    }

    // ---------------------------------------------------------------------------------

    private void pollLoop() {
        long idleWaitMillis = minPollMillis;
        while (!stopping()) {
            try {
                Optional<ReceivedMessage> next = client.consume(queue);
                if (next.isEmpty()) {
                    pause(idleWaitMillis);
                    idleWaitMillis = Math.min(idleWaitMillis * 2, maxPollMillis); // back off while idle
                    continue;
                }
                idleWaitMillis = minPollMillis; // messages are flowing again: poll eagerly
                process(next.get());
            } catch (MiniQueueException e) {
                // The client has already retried retryable failures. Either the broker is down
                // for longer than that, or the request is wrong: the queue does not exist yet,
                // or the key lacks the consume scope (401/403). Keep the worker alive and wait the
                // maximum before trying again, so an admin can fix the key without a restart.
                log.log(Level.WARNING, () -> "Polling queue '" + queue + "' failed: " + e.getMessage()
                        + ". Retrying in " + maxPollMillis + "ms.");
                pause(maxPollMillis);
            } catch (RuntimeException e) {
                log.log(Level.ERROR, () -> "Unexpected error while polling queue '" + queue + "'", e);
                pause(maxPollMillis);
            }
        }
    }

    private void process(ReceivedMessage message) {
        Lease lease = startHeartbeats(message);
        Exception handlerFailure = null;
        try {
            handler.handle(message);
        } catch (Exception e) {
            handlerFailure = e;
        } finally {
            if (lease != null) {
                lease.finish();
            }
        }

        if (lease != null && lease.isLost()) {
            // Clear the interrupt we sent, so this worker can go on polling. Shutdown does not
            // depend on the flag: stopping() also checks the stop signal.
            Thread.interrupted();
            log.log(Level.WARNING, () -> "Not acking or nacking message " + message.id() + " on queue '" + queue
                    + "': " + lease.lostReason() + ". The broker redelivers it, so another consumer may process it.");
            return;
        }
        if (handlerFailure != null) {
            Exception failure = handlerFailure;
            log.log(Level.WARNING, () -> "Handler failed for message " + message.id()
                    + " on queue '" + queue + "'; nacking it for redelivery", failure);
            settle("nack", message, () -> client.nack(message.id(), true));
            return;
        }
        settle("ack", message, () -> client.ack(message.id()));
    }

    /** Starts renewing this message's lease on the shared timer, or returns null when there is nothing to renew. */
    private Lease startHeartbeats(ReceivedMessage message) {
        ScheduledThreadPoolExecutor timer = heartbeats;
        if (timer == null || message.leaseSeconds() == null) {
            return null; // heartbeats are off, or the broker predates leases
        }
        long intervalMillis = Math.max(MIN_HEARTBEAT_MILLIS,
                message.leaseSeconds() * 1_000L / HEARTBEATS_PER_LEASE);
        Lease lease = new Lease(message, Thread.currentThread(), Duration.ofMillis(intervalMillis));
        try {
            lease.schedule(timer, intervalMillis);
        } catch (RejectedExecutionException closing) {
            return null; // close() already stopped the timer: handle the message without renewing
        }
        return lease;
    }

    /** Acks or nacks. A failure here never loses the message: the broker redelivers it. */
    private void settle(String action, ReceivedMessage message, Runnable call) {
        try {
            call.run();
        } catch (MiniQueueException.Conflict e) {
            // The lease ran out between our last heartbeat and this call, and the message was
            // redelivered. Our ack is rejected (fencing), and the handler may run again
            // elsewhere: that is why handlers must be idempotent.
            log.log(Level.WARNING, () -> "Could not " + action + " message " + message.id()
                    + ": " + e.getMessage() + ". Its lease probably ran out and it was redelivered.");
        } catch (MiniQueueException e) {
            log.log(Level.ERROR, () -> "Could not " + action + " message " + message.id()
                    + ": " + e.getMessage() + ". The broker will redeliver it when its lease runs out.");
        }
    }

    private boolean stopping() {
        return stopSignal.getCount() == 0 || Thread.currentThread().isInterrupted();
    }

    /** Sleeps, but wakes up immediately when close() is called. */
    private void pause(long millis) {
        try {
            stopSignal.await(millis, TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt(); // makes stopping() true, so the loop exits
        }
    }

    // ---------------------------------------------------------------------------------

    /**
     * The heartbeat timer for one message, and the handshake between the timer thread
     * and the worker. Both change the state under this object's lock, so the timer can
     * interrupt the worker only while the handler is still running: never during the
     * ack, and never while the worker is already polling for the next message.
     */
    private final class Lease implements Runnable {

        private final ReceivedMessage message;
        private final Thread worker;
        private final Duration callTimeout;
        private final long startedNanos = System.nanoTime();

        // Guarded by this
        private boolean handlerRunning = true;
        private String lostReason;
        private ScheduledFuture<?> timer;

        private Lease(ReceivedMessage message, Thread worker, Duration callTimeout) {
            this.message = message;
            this.worker = worker;
            // A heartbeat slower than the interval is no use: the next tick will try again.
            this.callTimeout = callTimeout;
        }

        synchronized void schedule(ScheduledThreadPoolExecutor executor, long intervalMillis) {
            // Under the lock, so a tick can never see timer == null when it needs to cancel it.
            // Fixed delay, not fixed rate: a slow heartbeat delays the next one instead of piling up.
            timer = executor.scheduleWithFixedDelay(this, intervalMillis, intervalMillis, TimeUnit.MILLISECONDS);
        }

        /** One tick. Never throws: an exception would silently cancel every later tick. */
        @Override
        public void run() {
            if (maxProcessingTime != null && System.nanoTime() - startedNanos > maxProcessingTime.toNanos()) {
                lose("the handler ran longer than maxProcessingTime (" + maxProcessingTime + ")");
                return;
            }
            synchronized (this) {
                if (!handlerRunning) {
                    return;
                }
            }
            try {
                // Outside the lock: the worker must be able to finish while this call is in flight.
                client.heartbeatOnce(message.id(), callTimeout);
            } catch (MiniQueueException.Conflict | MiniQueueException.NotFound e) {
                lose("the broker no longer holds it for us (" + e.getMessage() + ")");
            } catch (MiniQueueException e) {
                log.log(Level.WARNING, () -> "Heartbeat for message " + message.id() + " on queue '" + queue
                        + "' failed: " + e.getMessage() + ". Trying again on the next tick.");
            } catch (RuntimeException e) {
                log.log(Level.ERROR, () -> "Unexpected error sending a heartbeat for message " + message.id(), e);
            }
        }

        /** Gives the message up: stops the timer and interrupts the handler, if it is still running. */
        private synchronized void lose(String reason) {
            if (!handlerRunning) {
                return; // the handler already finished: the worker's ack decides what happens
            }
            handlerRunning = false;
            lostReason = reason;
            cancelTimer();
            log.log(Level.WARNING, () -> "Lost message " + message.id() + " on queue '" + queue + "': "
                    + reason + ". Interrupting its handler.");
            worker.interrupt(); // under the lock, so it lands before the worker reads isLost()
        }

        /** Called by the worker when the handler returns or throws. */
        synchronized void finish() {
            handlerRunning = false;
            cancelTimer();
        }

        synchronized boolean isLost() {
            return lostReason != null;
        }

        synchronized String lostReason() {
            return lostReason;
        }

        private void cancelTimer() {
            if (timer != null) {
                timer.cancel(false); // false: never interrupt a heartbeat call that is in flight
            }
        }
    }

    // ---------------------------------------------------------------------------------

    public static final class Builder {

        private final MiniQueueClient client;
        private final String queue;
        private final MessageHandler handler;
        private int concurrency = 1;
        private Duration minPollInterval = Duration.ofMillis(100);
        private Duration maxPollInterval = Duration.ofSeconds(5);
        private Duration shutdownTimeout = Duration.ofSeconds(30);
        private boolean heartbeat = true;
        private Duration maxProcessingTime;

        private Builder(MiniQueueClient client, String queue, MessageHandler handler) {
            this.client = Objects.requireNonNull(client, "client");
            this.queue = requireText(queue, "queue");
            this.handler = Objects.requireNonNull(handler, "handler");
        }

        /** Number of worker threads, each consuming and handling one message at a time. Default 1. */
        public Builder concurrency(int threads) {
            if (threads < 1) {
                throw new IllegalArgumentException("concurrency must be at least 1");
            }
            this.concurrency = threads;
            return this;
        }

        /** Idle polling starts at min and doubles up to max while the queue stays empty. Default 100ms to 5s. */
        public Builder pollInterval(Duration min, Duration max) {
            Objects.requireNonNull(min, "min");
            Objects.requireNonNull(max, "max");
            if (min.isNegative() || min.isZero() || max.compareTo(min) < 0) {
                throw new IllegalArgumentException("need 0 < min <= max");
            }
            this.minPollInterval = min;
            this.maxPollInterval = max;
            return this;
        }

        /** How long close() waits for in-flight handlers before interrupting them. Default 30s. */
        public Builder shutdownTimeout(Duration timeout) {
            Objects.requireNonNull(timeout, "timeout");
            if (timeout.isNegative()) {
                throw new IllegalArgumentException("shutdownTimeout must not be negative");
            }
            this.shutdownTimeout = timeout;
            return this;
        }

        /**
         * Renew each message's lease while its handler runs. Default true. Turn it off only
         * if every handler finishes well within the queue's lease: without heartbeats, a
         * handler that takes longer gets its message redelivered while still working on it.
         */
        public Builder heartbeat(boolean enabled) {
            this.heartbeat = enabled;
            return this;
        }

        /**
         * Stop heartbeating a message after this long, and interrupt its handler. Default: no
         * limit. Without one, a handler stuck forever (a deadlock, a call with no timeout)
         * holds its message forever too, because the heartbeats keep it alive. With one, the
         * lease runs out and the message is redelivered. Has no effect with heartbeats off.
         */
        public Builder maxProcessingTime(Duration limit) {
            Objects.requireNonNull(limit, "limit");
            if (limit.isNegative() || limit.isZero()) {
                throw new IllegalArgumentException("maxProcessingTime must be positive");
            }
            this.maxProcessingTime = limit;
            return this;
        }

        /** Builds the consumer without starting it. Call {@link MiniQueueConsumer#start()}. */
        public MiniQueueConsumer build() {
            return new MiniQueueConsumer(this);
        }

        private static String requireText(String value, String name) {
            if (value == null || value.isBlank()) {
                throw new IllegalArgumentException(name + " must not be blank");
            }
            return value;
        }
    }
}