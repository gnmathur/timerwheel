package dev.gmathur.timerwheel;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.RejectedExecutionException;
import org.junit.jupiter.api.Test;

/**
 * Single passes of the worker, driven by hand. The timer is built without starting its thread, and
 * the test sets the clock and calls {@code processOnce()} itself, so interleavings that are rare on a
 * real worker happen every time here.
 */
class WorkerPassTest {

    /** A clock the test sets, which can run a hook just before the next reading. */
    private static final class TestClock implements NanoClock {
        private long now;
        private Runnable beforeNextReading;

        @Override
        public long nanoTime() {
            Runnable hook = beforeNextReading;
            if (hook != null) {
                beforeNextReading = null;
                hook.run();
            }
            return now;
        }

        void set(Duration sinceStart) {
            now = sinceStart.toNanos();
        }
    }

    private final TestClock clock = new TestClock();
    private final List<String> fired = new ArrayList<>();

    private RealTimeWheelTimer newTimer(WheelTimer.Builder builder) {
        return new RealTimeWheelTimer(builder, clock);
    }

    private static Duration ms(long millis) {
        return Duration.ofMillis(millis);
    }

    @Test
    void aTimerThatArrivesDuringAPassStillFiresInDeadlineOrder() {
        RealTimeWheelTimer timer = newTimer(WheelTimer.builder());
        timer.schedule(() -> fired.add("due at 5 ms"), ms(5));
        timer.processOnce();

        // Just before the pass reads the clock, another caller schedules a timer and time moves on.
        clock.beforeNextReading = () -> {
            timer.schedule(() -> fired.add("due at 1 ms"), ms(1));
            clock.set(ms(5));
        };
        timer.processOnce();

        assertEquals(List.of("due at 1 ms", "due at 5 ms"), fired);
    }

    @Test
    void theFirstTimerAfterAnIdleSpellSkipsTheEmptyTicks() {
        TickCounter engine = new TickCounter();
        RealTimeWheelTimer timer = newTimer(WheelTimer.builder().engine(() -> engine));
        clock.set(Duration.ofDays(1));
        timer.schedule(() -> fired.add("task"), ms(3));
        timer.processOnce();
        assertEquals(List.of(), fired);

        clock.set(Duration.ofDays(1).plus(ms(3)));
        timer.processOnce();
        assertEquals(List.of("task"), fired);
        assertEquals(2, timer.stats().maxLagTicks(), "a day of sleep is not lag");
        assertTrue(engine.ticks < 10, "walked " + engine.ticks + " ticks");
    }

    @Test
    void aSimpleWheelAcceptsAShortDelayAfterAnIdleSpell() {
        RealTimeWheelTimer timer = newTimer(WheelTimer.builder().engine(() -> TickTimer.wheel(8)));
        clock.set(Duration.ofDays(1));
        timer.schedule(() -> fired.add("task"), ms(3));
        timer.processOnce();
        clock.set(Duration.ofDays(1).plus(ms(3)));
        timer.processOnce();
        assertEquals(List.of("task"), fired);
    }

    @Test
    void timersThatFellDueBeforeAnIdleWorkerWokeKeepTheirOrderAndCountAsLag() {
        RealTimeWheelTimer timer = newTimer(WheelTimer.builder());
        clock.set(ms(1_000));
        timer.processOnce();
        timer.schedule(() -> fired.add("due at 1005"), ms(5));
        timer.schedule(() -> fired.add("due at 1003"), ms(3));
        clock.set(ms(1_010)); // the worker was slow to wake up
        timer.processOnce();
        assertEquals(List.of("due at 1003", "due at 1005"), fired);
        assertEquals(7, timer.stats().maxLagTicks(), "the first timer was due 7 ticks ago");
    }

    @Test
    void cancelledTimersDoNotHoldBackTheJump() {
        TickCounter engine = new TickCounter();
        RealTimeWheelTimer timer = newTimer(WheelTimer.builder().engine(() -> engine));
        timer.schedule(() -> fired.add("cancelled"), ms(1)).cancel();
        clock.set(Duration.ofDays(1));
        timer.processOnce();
        assertEquals(List.of(), fired);
        assertEquals(0, engine.ticks);
        assertEquals(0, timer.stats().maxLagTicks());
    }

    @Test
    void aTimerTheEngineCannotHoldIsCancelledAndReported() {
        List<Throwable> errors = new ArrayList<>();
        RealTimeWheelTimer timer = newTimer(
                WheelTimer.builder().engine(() -> TickTimer.wheel(8)).onError(errors::add));
        Timeout tooLong = timer.schedule(() -> fired.add("too long"), ms(20));
        timer.schedule(() -> fired.add("fits"), ms(2));
        timer.processOnce();
        clock.set(ms(2));
        timer.processOnce();

        assertEquals(List.of("fits"), fired);
        assertTrue(tooLong.isCancelled());
        assertEquals(1, errors.size());
        assertInstanceOf(RejectedExecutionException.class, errors.get(0));
        assertInstanceOf(IllegalArgumentException.class, errors.get(0).getCause());
        assertEquals(new TimerStats(2, 1, 1, 0, 2, 1), timer.stats());
    }

    @Test
    void aValidTimerIsNotRejectedBecauseTheWorkerFellBehind() {
        List<Throwable> errors = new ArrayList<>();
        RealTimeWheelTimer timer = newTimer(
                WheelTimer.builder().engine(() -> TickTimer.wheel(8)).onError(errors::add));
        timer.schedule(() -> fired.add("due at 5"), ms(5));
        timer.processOnce();
        clock.set(ms(50)); // the worker stalls with a timer in the engine
        timer.schedule(() -> fired.add("due at 53"), ms(3));
        timer.processOnce();
        clock.set(ms(53));
        timer.processOnce();
        assertEquals(List.of("due at 5", "due at 53"), fired);
        assertEquals(List.of(), errors);
    }

    @Test
    void cancelledTimersCannotPileUpBeyondTheBacklogLimit() {
        RealTimeWheelTimer timer = newTimer(WheelTimer.builder().maxPending(1));
        int limit = 1 + RealTimeWheelTimer.BACKLOG_ALLOWANCE;
        for (int i = 0; i < limit; i++) {
            timer.schedule(() -> { }, ms(10)).cancel();
        }
        assertEquals(0, timer.pending());
        assertThrows(RejectedExecutionException.class, () -> timer.schedule(() -> { }, ms(10)));
        assertEquals(0, timer.pending(), "a rejected timer is not counted");
        assertEquals(limit, timer.stats().scheduled());

        timer.processOnce(); // the worker catches up, so there is room again
        timer.schedule(() -> fired.add("task"), ms(1));
        clock.set(ms(1));
        timer.processOnce();
        assertEquals(List.of("task"), fired);
    }

    @Test
    void timersThatKeepArrivingDoNotHoldUpAPass() {
        TickTimer engine = TickTimer.heap();
        RealTimeWheelTimer[] timer = new RealTimeWheelTimer[1];
        int[] handedOver = {0};
        // Every timer that enters the engine brings another one into the inbox, like a producer that
        // is always a little faster than the worker.
        TickTimer busy = (TickTimer) java.lang.reflect.Proxy.newProxyInstance(
                TickTimer.class.getClassLoader(), new Class<?>[] {TickTimer.class}, (proxy, method, args) -> {
                    if (method.getName().equals("schedule") && ++handedOver[0] < 1_000) {
                        timer[0].schedule(() -> { }, ms(500));
                    }
                    return method.invoke(engine, args);
                });
        timer[0] = newTimer(WheelTimer.builder().engine(() -> busy));
        timer[0].schedule(() -> fired.add("task"), ms(1));
        clock.set(ms(1));
        timer[0].processOnce();
        assertEquals(1, handedOver[0]);
        assertEquals(List.of("task"), fired);
    }

    /** The default engine, counting how many ticks it walks one by one. */
    private static final class TickCounter implements TickTimer {
        private final TickTimer engine = TickTimer.hierarchicalWheel(64);
        private long ticks;

        @Override
        public Timeout schedule(Runnable task, long delayTicks) {
            return engine.schedule(task, delayTicks);
        }

        @Override
        public void tick() {
            ticks++;
            engine.tick();
        }

        @Override
        public void advanceTo(long tick) {
            if (engine.pending() == 0) {
                engine.advanceTo(tick);
            } else {
                TickTimer.super.advanceTo(tick);
            }
        }

        @Override
        public long now() {
            return engine.now();
        }

        @Override
        public int pending() {
            return engine.pending();
        }

        @Override
        public List<Runnable> cancelAll() {
            return engine.cancelAll();
        }
    }
}
