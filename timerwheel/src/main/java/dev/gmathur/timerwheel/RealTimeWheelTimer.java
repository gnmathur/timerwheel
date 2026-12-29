package dev.gmathur.timerwheel;

import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.LongAdder;
import java.util.concurrent.locks.LockSupport;
import java.util.function.Consumer;

/**
 * The real-time, thread-safe {@link WheelTimer}: a worker thread that owns a single-threaded
 * {@link TickTimer} engine and drives it from a {@link NanoClock}.
 *
 * <h2>Design: confine the engine, hand off everything else</h2>
 * The engines are plain, single-threaded data structures. Rather than lock them, this class confines
 * the engine to one worker thread and lets other threads talk to it through two lock-free queues:
 * <ul>
 *   <li>{@code schedule()} creates a {@link Handle} and puts it on {@link #inbox}. The worker moves it
 *       into the engine on its next pass. The caller never touches the engine and never blocks.</li>
 *   <li>{@code cancel()} decides the outcome immediately with one compare-and-set on the handle's
 *       state, so the answer is exact and instant. It then puts the handle on {@link #cancellations}
 *       so the worker can unlink the engine node and free its memory early, instead of carrying a
 *       dead entry until its deadline.</li>
 * </ul>
 * This is the same shape as Netty's {@code HashedWheelTimer}: many producers, one consumer.
 *
 * <h2>Design: ticks are derived from the clock, not counted</h2>
 * Tick {@code k} happens at {@code start + k * tickNanos}. On each pass the worker computes which
 * tick the clock has reached and advances the engine to it. If the worker oversleeps (a GC pause, a
 * slow task), it simply processes the missed ticks in order on the next pass: timers fire late but
 * never out of order and never get lost. The lag is recorded in {@link TimerStats#maxLagTicks()}.
 *
 * <h2>Design: never early</h2>
 * A deadline is rounded <em>up</em> to a tick, so a task runs on the first tick at or after its
 * deadline.
 */
class RealTimeWheelTimer implements WheelTimer {

    private static final int RUNNING = 0;
    private static final int STOPPED = 1;

    /** How far the backlog may exceed {@code maxPending} before {@code schedule} rejects. */
    static final int BACKLOG_ALLOWANCE = 1 << 16;
    /** The worker is woken early each time the backlog reaches a multiple of this. A power of two. */
    static final int WAKE_EVERY = 1 << 12;

    private final TickTimer engine;           // confined to the worker (or to advance() when manual)
    private final NanoClock clock;
    private final long tickNanos;
    private final long startNanos;
    private final Executor executor;          // null: run on the worker
    private final Consumer<? super Throwable> onError;
    private final long maxPending;

    /** Newly scheduled handles, waiting to be moved into the engine. Many producers, one consumer. */
    private final Queue<Handle> inbox = new ConcurrentLinkedQueue<>();
    /**
     * How many handles are in the inbox, counting those cancelled there. {@link #pending} does not count
     * cancelled handles, but they take up memory until the worker removes them. Producers add one before
     * they hand over; the worker subtracts a whole pass at once, so the hot path pays for one update.
     */
    private final AtomicLong backlog = new AtomicLong();
    private final long maxBacklog;
    /** Handles cancelled after (possibly) reaching the engine, whose engine node can now be freed. */
    private final Queue<Handle> cancellations = new ConcurrentLinkedQueue<>();

    /** Whether the last pass left cancelled handles behind. Engine thread only. */
    private boolean moreToUnlink;
    /** Handles the engine refused on this pass, to be tried once more. Engine thread only. */
    private final Queue<Handle> refused = new ArrayDeque<>();

    private final AtomicInteger state = new AtomicInteger(RUNNING);
    private final AtomicLong pending = new AtomicLong();
    private final LongAdder scheduledCount = new LongAdder();
    private final LongAdder expiredCount = new LongAdder();
    private final LongAdder cancelledCount = new LongAdder();
    private volatile long ticks;              // written only by the thread that drives the engine
    private volatile long maxLagTicks;        // ditto

    private volatile Thread worker;
    private volatile boolean idle;

    RealTimeWheelTimer(WheelTimer.Builder config, NanoClock clock) {
        this(config, clock, true);
    }

    /**
     * @param shieldErrorHandler whether to protect the worker from an error handler that itself
     *        throws. The threaded timer must survive anything; the manual one lets failures propagate
     *        to the test that called {@code advance()}.
     */
    RealTimeWheelTimer(WheelTimer.Builder config, NanoClock clock, boolean shieldErrorHandler) {
        this.engine = Objects.requireNonNull(config.engine.get(), "engine supplier returned null");
        if (engine.now() != 0 || engine.pending() != 0) {
            throw new IllegalArgumentException("the engine supplier must return a new, unused engine");
        }
        this.clock = clock;
        this.tickNanos = config.tickDuration.toNanos();
        this.executor = config.executor;
        this.maxPending = config.maxPending;
        this.maxBacklog = maxPending > Long.MAX_VALUE - BACKLOG_ALLOWANCE
                ? Long.MAX_VALUE : maxPending + BACKLOG_ALLOWANCE;
        Consumer<? super Throwable> handler = config.onError;
        this.onError = shieldErrorHandler ? shielded(handler) : handler;
        this.startNanos = clock.nanoTime();
    }

    private static Consumer<Throwable> shielded(Consumer<? super Throwable> handler) {
        return error -> {
            try {
                handler.accept(error);
            } catch (Throwable handlerFailure) {
                handlerFailure.addSuppressed(error);
                Tasks.LOG_ERRORS.accept(handlerFailure);
            }
        };
    }

    void start(ThreadFactory threadFactory) {
        Thread thread = threadFactory.newThread(this::workerLoop);
        if (thread == null) {
            throw new IllegalStateException("threadFactory returned null");
        }
        worker = thread;
        thread.start();
    }

    // ---------------------------------------------------------------- any thread

    @Override
    public Timeout schedule(Runnable task, Duration delay) {
        Tasks.requireTask(task);
        Objects.requireNonNull(delay, "delay");
        if (delay.isNegative()) {
            throw new IllegalArgumentException("delay must not be negative, got " + delay);
        }
        if (state.get() != RUNNING) {
            throw new RejectedExecutionException("timer is stopped");
        }
        if (pending.incrementAndGet() > maxPending) {
            pending.decrementAndGet();
            throw new RejectedExecutionException("too many pending timeouts (maxPending = " + maxPending + ")");
        }
        long queued = backlog.incrementAndGet();
        if (queued > maxBacklog) {
            backlog.decrementAndGet();
            pending.decrementAndGet();
            throw new RejectedExecutionException("too many timeouts waiting for the worker (limit = " + maxBacklog + ")");
        }
        var handle = new Handle(task, deadlineTick(delay));
        scheduledCount.increment();
        inbox.add(handle);
        if (state.get() != RUNNING) {
            // We lost a race with stop(): it may already have drained the inbox. Make sure the handle
            // ends up cancelled, so nobody waits on it forever.
            handle.cancel();
            throw new RejectedExecutionException("timer is stopped");
        }
        if ((queued & (WAKE_EVERY - 1)) == 0) {
            LockSupport.unpark(worker); // don't let the queue grow until the next tick, which may be far off
        } else {
            wakeWorkerIfIdle();
        }
        return handle;
    }

    /** The first tick at or after now + delay, saturating instead of overflowing for huge delays. */
    private long deadlineTick(Duration delay) {
        long delayNanos;
        try {
            delayNanos = delay.toNanos();
        } catch (ArithmeticException tooLong) {
            delayNanos = Long.MAX_VALUE;
        }
        long elapsed = clock.nanoTime() - startNanos;
        long deadlineNanos = elapsed > Long.MAX_VALUE - delayNanos ? Long.MAX_VALUE : elapsed + delayNanos;
        return Math.ceilDiv(deadlineNanos, tickNanos);
    }

    private void wakeWorkerIfIdle() {
        // Pairs with waitForWork(): we publish to the inbox, then read `idle`; the worker writes
        // `idle`, then reads the inbox. Both are volatile, so at least one of us sees the other's
        // write, and a wake-up can never be lost.
        if (idle) {
            LockSupport.unpark(worker);
        }
    }

    /** How many handles are waiting in the inbox. For tests. */
    long backlog() {
        return backlog.get();
    }

    @Override
    public long pending() {
        return pending.get();
    }

    @Override
    public TimerStats stats() {
        return new TimerStats(scheduledCount.sum(), expiredCount.sum(), cancelledCount.sum(),
                pending.get(), ticks, maxLagTicks);
    }

    @Override
    public List<Timeout> stop() {
        if (Thread.currentThread() == worker) {
            throw new IllegalStateException("stop() must not be called from a task running on the timer's own thread");
        }
        if (!state.compareAndSet(RUNNING, STOPPED)) {
            return List.of();
        }
        Thread thread = worker;
        if (thread != null) {
            LockSupport.unpark(thread);
            joinUninterruptibly(thread);
        }
        return drainUnrun();
    }

    private static void joinUninterruptibly(Thread thread) {
        boolean interrupted = false;
        while (true) {
            try {
                thread.join();
                break;
            } catch (InterruptedException e) {
                interrupted = true;
            }
        }
        if (interrupted) {
            Thread.currentThread().interrupt();
        }
    }

    /** Cancels everything left in the engine and the inbox. Only called once the engine is quiet. */
    List<Timeout> drainUnrun() {
        List<Timeout> unrun = new ArrayList<>();
        for (Runnable task : engine.cancelAll()) {
            Handle handle = (Handle) task;
            if (handle.cancel()) {
                unrun.add(handle);
            }
        }
        Handle handle;
        while ((handle = inbox.poll()) != null) {
            if (handle.cancel()) {
                unrun.add(handle);
            }
        }
        while ((handle = refused.poll()) != null) { // only if the engine failed part-way through a pass
            if (handle.cancel()) {
                unrun.add(handle);
            }
        }
        cancellations.clear();
        return List.copyOf(unrun);
    }

    /** Whether anything is scheduled or waiting to be handed to the engine. Engine thread only. */
    boolean hasWork() {
        return engine.pending() > 0 || !inbox.isEmpty();
    }

    /** The clock reading at which the engine's next tick happens. Engine thread only. */
    long nextTickNanos() {
        return startNanos + (engine.now() + 1) * tickNanos;
    }

    boolean isStopped() {
        return state.get() != RUNNING;
    }

    // ---------------------------------------------------------------- the engine's thread only

    private void workerLoop() {
        while (state.get() == RUNNING) {
            Thread.interrupted(); // interrupts are not a way to stop the timer; stop() is
            try {
                processOnce();
            } catch (Throwable failure) {
                // Only an engine or a clock can get us here, because tasks are already shielded. Every
                // pending timer depends on this thread, so report the failure and carry on.
                onError.accept(failure);
            }
            waitForWork();
        }
    }

    /** One pass: take in new and cancelled handles, then catch the engine up with the clock. */
    void processOnce() {
        // Design note: read the clock before emptying the inbox. Every timer handed over before this
        // reading then enters the engine before the engine advances, so it fires in deadline order.
        // The other way round, a timer could arrive after the inbox was emptied and already be due by
        // the time the clock was read, and later deadlines would fire ahead of it.
        long target = Math.floorDiv(clock.nanoTime() - startNanos, tickNanos);
        // Design note: each pass takes in only what was there when it started. Producers that keep adding
        // cannot then hold up the timers that are due.
        long toInsert = backlog.get();
        if (engine.pending() == 0) {
            skipEmptyTicks(target, toInsert);
        }
        long inserted = 0;
        Handle handle;
        while (inserted < toInsert && (handle = inbox.poll()) != null) {
            inserted++;
            if (handle.isPending() && tryInsert(handle) != null) {
                refused.add(handle);
            }
        }
        backlog.addAndGet(-inserted);
        long toUnlink = Math.max(BACKLOG_ALLOWANCE, 2 * inserted); // more than arrives, so it catches up
        while (toUnlink > 0 && (handle = cancellations.poll()) != null) {
            toUnlink--;
            if (handle.engineTimeout != null) {
                handle.engineTimeout.cancel(); // frees the bucket slot now rather than at the deadline
            }
        }
        moreToUnlink = toUnlink == 0; // if so, start the next pass without waiting for a tick
        // One tick per pass is on time; every extra tick in the same pass was overdue.
        long lag = target - engine.now() - 1;
        if (lag > maxLagTicks) {
            maxLagTicks = lag;
        }
        if (target > engine.now()) {
            engine.advanceTo(target);
        }
        ticks = engine.now();
        while ((handle = refused.poll()) != null) {
            // Design note: a second try, now that the engine has caught up with the clock. An engine with
            // a delay limit counts from its own current tick, so if it was behind, even a short delay
            // can have looked too long the first time.
            Throwable reason = handle.isPending() ? tryInsert(handle) : null;
            if (reason != null && handle.cancel()) {
                onError.accept(new RejectedExecutionException("the engine refused " + handle, reason));
            }
        }
    }

    /** Puts a handle in the engine. Returns why the engine refused it, or null if it did not. */
    private Throwable tryInsert(Handle handle) {
        // A deadline that has already passed fires on the very next tick: late, never early.
        long delay = Math.max(1, handle.deadlineTick - engine.now());
        try {
            handle.engineTimeout = engine.schedule(handle, delay);
            return null;
        } catch (Throwable reason) {
            return reason;
        }
    }

    /**
     * Moves an empty engine straight to where the work is, before new timers go in. An idle worker
     * sleeps through any number of ticks. If a timer went in first, the engine would no longer be empty
     * and would have to walk all of those ticks one by one.
     *
     * <p>The engine stops one tick short of the earliest new deadline, or of {@code target} if that
     * comes first. Timers that are already overdue therefore still fire in deadline order, and only the
     * ticks a timer really waited for count as lag.
     */
    private void skipEmptyTicks(long target, long arrivals) {
        long stop = target;
        boolean anyPending = false;
        for (Handle handle : inbox) {
            if (arrivals-- <= 0) {
                break; // the rest belong to the next pass
            }
            if (handle.isPending()) {
                anyPending = true;
                stop = Math.min(stop, handle.deadlineTick);
            }
        }
        if (anyPending) {
            stop--;
        }
        if (stop > engine.now()) {
            engine.advanceTo(stop);
        }
    }

    private void waitForWork() {
        if (engine.pending() == 0) {
            // Nothing to fire: sleep until someone schedules something, instead of ticking for nothing.
            idle = true;
            try {
                if (inbox.isEmpty() && state.get() == RUNNING) {
                    LockSupport.park(this);
                }
            } finally {
                idle = false;
            }
        } else if (!moreToUnlink) {
            long waitNanos = nextTickNanos() - clock.nanoTime();
            if (waitNanos > 0) {
                LockSupport.parkNanos(this, waitNanos);
            }
        }
    }

    private void dispatch(Runnable task) {
        if (executor == null) {
            Tasks.runSafely(task, onError);
            return;
        }
        try {
            executor.execute(() -> Tasks.runSafely(task, onError));
        } catch (RejectedExecutionException rejected) {
            onError.accept(rejected);
        }
    }

    // ---------------------------------------------------------------- the handle

    /**
     * The caller's view of one timeout, safe to use from any thread.
     *
     * <p>Design note: the outcome is a single {@code int} decided by compare-and-set, so a cancel
     * racing with expiry has exactly one winner, and both sides learn the answer without a lock. A
     * {@link VarHandle} on a volatile field does that without the extra object an
     * {@code AtomicInteger} per timeout would cost.
     */
    final class Handle implements Timeout, Runnable {

        private static final int PENDING = 0;
        private static final int EXPIRED = 1;
        private static final int CANCELLED = 2;
        private static final VarHandle STATE;

        static {
            try {
                STATE = MethodHandles.lookup().findVarHandle(Handle.class, "outcome", int.class);
            } catch (ReflectiveOperationException e) {
                throw new ExceptionInInitializerError(e);
            }
        }

        private final Runnable task;
        private final long deadlineTick;
        private volatile int outcome = PENDING;
        /** The engine's node for this handle. Touched only by the thread that drives the engine. */
        private Timeout engineTimeout;

        Handle(Runnable task, long deadlineTick) {
            this.task = task;
            this.deadlineTick = deadlineTick;
        }

        boolean isPending() {
            return outcome == PENDING;
        }

        @Override
        public boolean cancel() {
            if (!STATE.compareAndSet(this, PENDING, CANCELLED)) {
                return false;
            }
            pending.decrementAndGet();
            cancelledCount.increment();
            if (state.get() == RUNNING) {
                cancellations.add(this);
            }
            return true;
        }

        /** Called by the engine, on the engine's thread, when the deadline tick arrives. */
        @Override
        public void run() {
            if (STATE.compareAndSet(this, PENDING, EXPIRED)) {
                pending.decrementAndGet();
                expiredCount.increment();
                dispatch(task);
            }
        }

        @Override
        public boolean isCancelled() {
            return outcome == CANCELLED;
        }

        @Override
        public boolean isExpired() {
            return outcome == EXPIRED;
        }

        @Override
        public String toString() {
            return "Timeout[tick=" + deadlineTick + ", " + switch (outcome) {
                case PENDING -> "pending";
                case EXPIRED -> "expired";
                default -> "cancelled";
            } + "]";
        }
    }

    // ---------------------------------------------------------------- manual mode

    /** A clock that only moves when told to. */
    private static final class ManualClock implements NanoClock {
        private volatile long now;

        @Override
        public long nanoTime() {
            return now;
        }
    }

    /**
     * The same timer with no worker thread: {@link #advance} moves the clock and runs one pass on the
     * calling thread. Everything else, handoff included, is shared with the real thing, so tests of
     * user code exercise the real paths.
     */
    static final class Manual extends RealTimeWheelTimer implements ManualWheelTimer {

        private final ManualClock clock;
        private volatile Thread advancing;

        Manual(WheelTimer.Builder config) {
            this(config, new ManualClock());
        }

        private Manual(WheelTimer.Builder config, ManualClock clock) {
            super(config, clock, false);
            this.clock = clock;
        }

        @Override
        public synchronized void advance(Duration duration) {
            Objects.requireNonNull(duration, "duration");
            if (duration.isNegative()) {
                throw new IllegalArgumentException("duration must not be negative, got " + duration);
            }
            if (isStopped()) {
                return;
            }
            long target = Math.addExact(clock.now, duration.toNanos());
            advancing = Thread.currentThread();
            try {
                processOnce();
                // Design note: walk the clock one tick at a time while anything is scheduled, so a
                // task that schedules another one sees the virtual time it fired at, exactly as it
                // would on the worker thread. With nothing scheduled, jump straight to the end.
                while (clock.now < target && !isStopped()) {
                    clock.now = hasWork() ? Math.min(target, nextTickNanos()) : target;
                    processOnce();
                }
            } finally {
                advancing = null;
            }
        }

        @Override
        public Duration elapsed() {
            return Duration.ofNanos(clock.now);
        }

        @Override
        public List<Timeout> stop() {
            if (Thread.currentThread() == advancing) {
                throw new IllegalStateException("stop() must not be called from a task while advance() is running");
            }
            synchronized (this) { // wait for an advance() on another thread to finish
                return super.stop();
            }
        }
    }
}
