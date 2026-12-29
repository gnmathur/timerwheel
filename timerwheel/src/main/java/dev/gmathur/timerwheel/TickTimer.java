package dev.gmathur.timerwheel;

import java.util.List;
import java.util.function.Consumer;

/**
 * A single-threaded timer engine driven by an explicit, discrete clock.
 *
 * <p>Time is a counter of ticks that moves forward only when {@link #tick()} or {@link #advanceTo}
 * is called. There are no threads and no wall clock in here. That makes engines easy to test
 * deterministically, and lets {@link WheelTimer} put any engine behind a real clock.
 *
 * <p><b>Threading:</b> engines are not thread-safe. Use one from a single thread, or confine it as
 * {@link WheelTimer} does. Tasks run on the thread that calls {@code tick()}. A task may schedule and
 * cancel timers on the same engine, but must not call {@code tick()} or {@code advanceTo()}.
 *
 * <p><b>Ordering:</b> tasks due on the same tick run in the order they were scheduled.
 *
 * <p><b>Failures:</b> a task that throws never stops the clock; its exception goes to the error
 * handler the engine was created with.
 */
public interface TickTimer {

    /**
     * Runs {@code task} once, {@code delayTicks} ticks from now. A task scheduled from inside another
     * task never runs during the current tick.
     *
     * @throws IllegalArgumentException if {@code delayTicks} is less than 1, or longer than this
     *         engine supports
     * @throws NullPointerException if {@code task} is null
     */
    Timeout schedule(Runnable task, long delayTicks);

    /** Moves time forward by one tick, then runs every task that is now due. */
    void tick();

    /**
     * Moves time forward to {@code tick}, running due tasks along the way exactly as if
     * {@link #tick()} had been called repeatedly. Engines skip straight there when nothing is pending.
     *
     * @throws IllegalArgumentException if {@code tick} is in the past
     */
    default void advanceTo(long tick) {
        if (tick < now()) {
            throw new IllegalArgumentException("cannot move back in time from " + now() + " to " + tick);
        }
        while (now() < tick) {
            tick();
        }
    }

    /** The current tick. A new engine starts at 0. */
    long now();

    /** How many tasks are scheduled but have neither run nor been cancelled. */
    int pending();

    /**
     * Cancels every pending task.
     *
     * @return the tasks that will now never run, in no particular order
     */
    List<Runnable> cancelAll();

    // ---------------------------------------------------------------- factories
    //
    // Callers only ever see this interface. The implementations are package-private, so they can be
    // renamed, rewritten or replaced without breaking anyone.

    /** A binary heap: O(log n) per operation. The reference implementation the wheels are tested against. */
    static TickTimer heap() {
        return heap(Tasks.LOG_ERRORS);
    }

    /** A binary heap. Tasks that throw are passed to {@code onError}. */
    static TickTimer heap(Consumer<? super Throwable> onError) {
        return new HeapTimer(onError);
    }

    /**
     * A single timing wheel with {@code wheelSize} buckets (a power of two). O(1) everything, but
     * delays must be shorter than the wheel. Mostly of teaching value; prefer
     * {@link #hierarchicalWheel(int)} for real use.
     */
    static TickTimer wheel(int wheelSize) {
        return wheel(wheelSize, Tasks.LOG_ERRORS);
    }

    /** A single timing wheel. Tasks that throw are passed to {@code onError}. */
    static TickTimer wheel(int wheelSize, Consumer<? super Throwable> onError) {
        return new SimpleWheelTimer(wheelSize, onError);
    }

    /**
     * A hashed timing wheel with {@code wheelSize} buckets (a power of two) that accepts any delay by
     * counting the laps each timer must still wait, in the style of Netty's {@code HashedWheelTimer}.
     * O(1) schedule and cancel; each tick visits every timer in its bucket.
     */
    static TickTimer hashedWheel(int wheelSize) {
        return hashedWheel(wheelSize, Tasks.LOG_ERRORS);
    }

    /** A hashed timing wheel. Tasks that throw are passed to {@code onError}. */
    static TickTimer hashedWheel(int wheelSize, Consumer<? super Throwable> onError) {
        return new HashedWheelTimer(wheelSize, onError);
    }

    /**
     * A hierarchical timing wheel: a stack of wheels of {@code wheelSize} buckets (a power of two),
     * each covering {@code wheelSize} times the span of the one below. Accepts any delay. O(1) schedule
     * and cancel; each timer is moved down (cascaded) at most once per level.
     */
    static TickTimer hierarchicalWheel(int wheelSize) {
        return hierarchicalWheel(wheelSize, Tasks.LOG_ERRORS);
    }

    /** A hierarchical timing wheel. Tasks that throw are passed to {@code onError}. */
    static TickTimer hierarchicalWheel(int wheelSize, Consumer<? super Throwable> onError) {
        return new HierarchicalWheelTimer(wheelSize, onError);
    }
}
