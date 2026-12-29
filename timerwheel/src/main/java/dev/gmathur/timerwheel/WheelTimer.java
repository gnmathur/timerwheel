package dev.gmathur.timerwheel;

import java.time.Duration;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import java.util.function.Supplier;

/**
 * A thread-safe timer that runs tasks after a delay, on a real clock.
 *
 * <pre>{@code
 * try (WheelTimer timer = WheelTimer.builder().tickDuration(Duration.ofMillis(10)).build()) {
 *     Timeout timeout = timer.schedule(() -> System.out.println("too slow!"), Duration.ofSeconds(30));
 *     // ... the response arrived in time:
 *     timeout.cancel();
 * }
 * }</pre>
 *
 * <h2>Guarantees</h2>
 * <ul>
 *   <li>A task never runs early. It runs on the first tick at or after its deadline, so typically
 *       up to one tick late, plus however long the worker is delayed by the OS, GC or other tasks.</li>
 *   <li>{@code schedule} and {@link Timeout#cancel()} are safe to call from any thread, and never block.</li>
 *   <li>Tasks run on the timer's single worker thread, unless an {@link Builder#executor executor} is
 *       configured. On the worker, tasks must be short: a slow task delays every other timer.</li>
 *   <li>A task that throws never stops the timer. Its exception goes to the error handler.</li>
 * </ul>
 */
public interface WheelTimer extends AutoCloseable {

    /**
     * Runs {@code task} once, after {@code delay}.
     *
     * @throws RejectedExecutionException if the timer is stopped, or if {@link Builder#maxPending}
     *         timeouts are already pending, or too many are waiting for the worker
     * @throws IllegalArgumentException if {@code delay} is negative
     */
    Timeout schedule(Runnable task, Duration delay);

    /** Runs {@code task} once, after {@code delay} in {@code unit}. */
    default Timeout schedule(Runnable task, long delay, TimeUnit unit) {
        return schedule(task, Duration.of(delay, unit.toChronoUnit()));
    }

    /** How many timeouts are scheduled and have neither run nor been cancelled. */
    long pending();

    /** A snapshot of the timer's counters. */
    TimerStats stats();

    /**
     * Stops the timer: no more tasks run, and further calls to {@code schedule} are rejected. Waits for
     * the worker thread to finish the task it is running, if any. Calling it again does nothing.
     *
     * @return the timeouts that will now never run; each is marked cancelled
     * @throws IllegalStateException if called from one of the timer's own tasks on the worker thread,
     *         which would mean waiting for itself
     */
    List<Timeout> stop();

    /** Same as {@link #stop()}, ignoring the result, so the timer works with try-with-resources. */
    @Override
    default void close() {
        stop();
    }

    /** Starts configuring a timer. */
    static Builder builder() {
        return new Builder();
    }

    /**
     * Configures and creates a {@link WheelTimer}. Every setting has a sensible default, so
     * {@code WheelTimer.builder().build()} works as is.
     */
    final class Builder {

        private static final AtomicInteger THREAD_IDS = new AtomicInteger();

        Duration tickDuration = Duration.ofMillis(1);
        Supplier<? extends TickTimer> engine = () -> TickTimer.hierarchicalWheel(64);
        NanoClock clock = NanoClock.system();
        ThreadFactory threadFactory = task -> {
            Thread thread = new Thread(task, "timerwheel-" + THREAD_IDS.incrementAndGet());
            thread.setDaemon(true); // a forgotten timer must not keep the JVM alive
            return thread;
        };
        Executor executor; // null: run tasks on the worker thread
        Consumer<? super Throwable> onError = Tasks.LOG_ERRORS;
        long maxPending = Long.MAX_VALUE;

        Builder() {
        }

        /**
         * The resolution of the timer. Shorter ticks mean more precise firing, but the worker wakes up
         * more often while timers are pending. Default: 1 ms.
         */
        public Builder tickDuration(Duration tickDuration) {
            Objects.requireNonNull(tickDuration, "tickDuration");
            if (tickDuration.isNegative() || tickDuration.isZero()) {
                throw new IllegalArgumentException("tickDuration must be positive, got " + tickDuration);
            }
            this.tickDuration = tickDuration;
            return this;
        }

        /**
         * The engine that stores the timeouts, for example {@code () -> TickTimer.hashedWheel(512)}.
         * Called once, when the timer is built. The engine is confined to the worker thread.
         * Default: a hierarchical wheel of 64 buckets per level, which handles any delay.
         *
         * <p>{@link TickTimer#wheel} limits how long a delay can be. The worker finds out only after
         * {@code schedule} has returned, so a timeout the engine refuses is cancelled, and a
         * {@link RejectedExecutionException} goes to {@link #onError}.
         */
        public Builder engine(Supplier<? extends TickTimer> engine) {
            this.engine = Objects.requireNonNull(engine, "engine");
            return this;
        }

        /** The clock. Default: {@link NanoClock#system()}. */
        public Builder clock(NanoClock clock) {
            this.clock = Objects.requireNonNull(clock, "clock");
            return this;
        }

        /**
         * Creates the worker thread. Default: a daemon platform thread named {@code timerwheel-N}. A
         * platform thread is the right default because the worker spends its life parked with timed
         * waits, and it must not be starved by a busy virtual-thread scheduler.
         */
        public Builder threadFactory(ThreadFactory threadFactory) {
            this.threadFactory = Objects.requireNonNull(threadFactory, "threadFactory");
            return this;
        }

        /**
         * Where tasks run. By default they run on the worker thread itself, which is fastest but
         * requires tasks to be short. For slow or blocking tasks, pass an executor, for example
         * {@code Executors.newVirtualThreadPerTaskExecutor()}.
         */
        public Builder executor(Executor executor) {
            this.executor = Objects.requireNonNull(executor, "executor");
            return this;
        }

        /** Receives anything a task throws, and executor or engine rejections. Default: log it. */
        public Builder onError(Consumer<? super Throwable> onError) {
            this.onError = Objects.requireNonNull(onError, "onError");
            return this;
        }

        /**
         * The most timeouts that may be pending at once. Beyond it, {@code schedule} throws
         * {@link RejectedExecutionException} rather than letting memory grow without bound. Default:
         * unlimited.
         *
         * <p>A cancelled timeout stops counting at once, but it takes up memory until the worker removes
         * it. If callers schedule and cancel faster than the worker can keep up, {@code schedule} also
         * throws once more than {@code maxPending + 65,536} timeouts are waiting for the worker.
         */
        public Builder maxPending(long maxPending) {
            if (maxPending < 1) {
                throw new IllegalArgumentException("maxPending must be at least 1, got " + maxPending);
            }
            this.maxPending = maxPending;
            return this;
        }

        /** Creates the timer and starts its worker thread. */
        public WheelTimer build() {
            var timer = new RealTimeWheelTimer(this, clock);
            timer.start(threadFactory);
            return timer;
        }

        /**
         * Creates a timer with no worker thread and a manual clock, for testing code that uses timers.
         * Time moves only when you call {@link ManualWheelTimer#advance}, and tasks run on the calling
         * thread (or the configured executor). The {@link #clock} and {@link #threadFactory} settings
         * are ignored.
         */
        public ManualWheelTimer buildManual() {
            return new RealTimeWheelTimer.Manual(this);
        }
    }
}
