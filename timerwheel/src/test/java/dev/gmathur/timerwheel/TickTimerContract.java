package dev.gmathur.timerwheel;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.function.Consumer;
import org.junit.jupiter.api.Test;

/**
 * The behaviour every {@link TickTimer} engine promises. Each engine's test class implements this
 * interface and inherits every test, so a new engine is checked against the whole contract by
 * writing one factory method.
 *
 * <p>Delays here stay below 16 ticks so that even the simple wheel (whose wheel size bounds the
 * delay) can run them. Longer delays live in {@link UnboundedDelayContract}.
 */
interface TickTimerContract {

    /** A new engine that reports task failures to {@code onError}. */
    TickTimer newTimer(Consumer<? super Throwable> onError);

    default TickTimer newTimer() {
        return newTimer(error -> {
            throw new AssertionError("unexpected task failure", error);
        });
    }

    // ---------------------------------------------------------------- basics

    @Test
    default void startsEmptyAtTickZero() {
        TickTimer timer = newTimer();
        assertEquals(0, timer.now());
        assertEquals(0, timer.pending());
    }

    @Test
    default void firesOnExactlyTheDeadlineTick() {
        TickTimer timer = newTimer();
        List<Long> firedAt = new ArrayList<>();
        timer.schedule(() -> firedAt.add(timer.now()), 5);

        for (int i = 0; i < 4; i++) {
            timer.tick();
        }
        assertEquals(List.of(), firedAt, "must not fire early");
        timer.tick();
        assertEquals(List.of(5L), firedAt);
        for (int i = 0; i < 10; i++) {
            timer.tick();
        }
        assertEquals(List.of(5L), firedAt, "must fire exactly once");
    }

    @Test
    default void delayOfOneFiresOnTheNextTick() {
        TickTimer timer = newTimer();
        int[] runs = {0};
        timer.schedule(() -> runs[0]++, 1);
        timer.tick();
        assertEquals(1, runs[0]);
    }

    @Test
    default void tasksDueOnTheSameTickRunInScheduleOrder() {
        TickTimer timer = newTimer();
        List<String> order = new ArrayList<>();
        timer.schedule(() -> order.add("a"), 3);
        timer.tick();
        timer.schedule(() -> order.add("b"), 2); // same deadline (3), scheduled later
        timer.schedule(() -> order.add("c"), 2);
        timer.advanceTo(3);
        assertEquals(List.of("a", "b", "c"), order);
    }

    @Test
    default void differentDeadlinesRunInDeadlineOrder() {
        TickTimer timer = newTimer();
        List<Integer> order = new ArrayList<>();
        for (int delay : new int[] {9, 2, 7, 1, 5}) {
            timer.schedule(() -> order.add(delay), delay);
        }
        timer.advanceTo(10);
        assertEquals(List.of(1, 2, 5, 7, 9), order);
    }

    @Test
    default void pendingCountsOnlyLiveTasks() {
        TickTimer timer = newTimer();
        Timeout a = timer.schedule(() -> { }, 2);
        timer.schedule(() -> { }, 4);
        assertEquals(2, timer.pending());
        a.cancel();
        assertEquals(1, timer.pending());
        timer.advanceTo(4);
        assertEquals(0, timer.pending());
    }

    // ---------------------------------------------------------------- the handle

    @Test
    default void cancelBeforeTheDeadlineStopsTheTask() {
        TickTimer timer = newTimer();
        int[] runs = {0};
        Timeout t = timer.schedule(() -> runs[0]++, 3);
        assertTrue(t.cancel());
        assertTrue(t.isCancelled());
        assertFalse(t.isExpired());
        timer.advanceTo(10);
        assertEquals(0, runs[0]);
    }

    @Test
    default void cancelIsIdempotent() {
        TickTimer timer = newTimer();
        Timeout t = timer.schedule(() -> { }, 3);
        assertTrue(t.cancel());
        assertFalse(t.cancel(), "second cancel changes nothing");
        assertEquals(0, timer.pending());
    }

    @Test
    default void cancelAfterExpiryReturnsFalse() {
        TickTimer timer = newTimer();
        Timeout t = timer.schedule(() -> { }, 1);
        timer.tick();
        assertTrue(t.isExpired());
        assertFalse(t.cancel());
        assertFalse(t.isCancelled());
    }

    @Test
    default void handleIsExpiredWhileItsTaskRuns() {
        TickTimer timer = newTimer();
        Timeout[] self = new Timeout[1];
        boolean[] seen = new boolean[2];
        self[0] = timer.schedule(() -> {
            seen[0] = self[0].isExpired();
            seen[1] = self[0].cancel();
        }, 2);
        timer.advanceTo(2);
        assertTrue(seen[0], "isExpired() inside the task");
        assertFalse(seen[1], "a running task cannot cancel itself");
    }

    // ---------------------------------------------------------------- re-entrancy

    @Test
    default void aTaskCanScheduleAnotherTask() {
        TickTimer timer = newTimer();
        List<Long> firedAt = new ArrayList<>();
        timer.schedule(() -> timer.schedule(() -> firedAt.add(timer.now()), 3), 2);
        timer.advanceTo(20);
        assertEquals(List.of(5L), firedAt);
    }

    @Test
    default void aTaskScheduledDuringATickNeverRunsInThatTick() {
        TickTimer timer = newTimer();
        List<Long> firedAt = new ArrayList<>();
        timer.schedule(() -> timer.schedule(() -> firedAt.add(timer.now()), 1), 1);
        timer.tick();
        assertEquals(List.of(), firedAt);
        timer.tick();
        assertEquals(List.of(2L), firedAt);
    }

    @Test
    default void aTaskCanCancelAnotherTaskDueOnTheSameTick() {
        TickTimer timer = newTimer();
        List<String> ran = new ArrayList<>();
        Timeout[] second = new Timeout[1];
        timer.schedule(() -> {
            ran.add("first");
            assertTrue(second[0].cancel());
        }, 4);
        second[0] = timer.schedule(() -> ran.add("second"), 4);
        timer.advanceTo(4);
        assertEquals(List.of("first"), ran);
        assertEquals(0, timer.pending());
    }

    @Test
    default void aTaskCanCancelAPeerDueLater() {
        TickTimer timer = newTimer();
        int[] runs = {0};
        Timeout later = timer.schedule(() -> runs[0]++, 9);
        timer.schedule(later::cancel, 2);
        timer.advanceTo(12);
        assertEquals(0, runs[0]);
    }

    @Test
    default void periodicTaskByRescheduling() {
        TickTimer timer = newTimer();
        List<Long> beats = new ArrayList<>();
        Runnable[] beat = new Runnable[1];
        beat[0] = () -> {
            beats.add(timer.now());
            if (beats.size() < 4) {
                timer.schedule(beat[0], 3);
            }
        };
        timer.schedule(beat[0], 3);
        timer.advanceTo(30);
        assertEquals(List.of(3L, 6L, 9L, 12L), beats);
    }

    // ---------------------------------------------------------------- failures

    @Test
    default void aFailingTaskGoesToTheErrorHandlerAndTheClockKeepsGoing() {
        List<Throwable> errors = new ArrayList<>();
        TickTimer timer = newTimer(errors::add);
        List<String> ran = new ArrayList<>();
        RuntimeException boom = new IllegalStateException("boom");
        timer.schedule(() -> { throw boom; }, 2);
        timer.schedule(() -> ran.add("after"), 2);
        timer.schedule(() -> ran.add("later"), 3);
        timer.advanceTo(3);
        assertEquals(List.of(boom), errors);
        assertEquals(List.of("after", "later"), ran);
    }

    @Test
    default void errorsAreCaughtNotJustExceptions() {
        List<Throwable> errors = new ArrayList<>();
        TickTimer timer = newTimer(errors::add);
        timer.schedule(() -> { throw new StackOverflowError("deep"); }, 1);
        assertDoesNotThrow(timer::tick);
        assertInstanceOf(StackOverflowError.class, errors.getFirst());
    }

    // ---------------------------------------------------------------- arguments

    @Test
    default void rejectsANullTask() {
        assertThrows(NullPointerException.class, () -> newTimer().schedule(null, 1));
    }

    @Test
    default void rejectsDelaysBelowOne() {
        TickTimer timer = newTimer();
        assertThrows(IllegalArgumentException.class, () -> timer.schedule(() -> { }, 0));
        assertThrows(IllegalArgumentException.class, () -> timer.schedule(() -> { }, -5));
        assertEquals(0, timer.pending());
    }

    // ---------------------------------------------------------------- advanceTo and cancelAll

    @Test
    default void advanceToRunsEverythingOnTheWay() {
        TickTimer timer = newTimer();
        List<Long> firedAt = new ArrayList<>();
        for (int delay = 1; delay <= 12; delay++) {
            timer.schedule(() -> firedAt.add(timer.now()), delay);
        }
        timer.advanceTo(12);
        assertEquals(12, timer.now());
        assertEquals(List.of(1L, 2L, 3L, 4L, 5L, 6L, 7L, 8L, 9L, 10L, 11L, 12L), firedAt);
    }

    @Test
    default void advanceToWithNothingPendingJustMovesTheClock() {
        TickTimer timer = newTimer();
        timer.advanceTo(1_000_000_000L);
        assertEquals(1_000_000_000L, timer.now());
        List<Long> firedAt = new ArrayList<>();
        timer.schedule(() -> firedAt.add(timer.now()), 3);
        timer.advanceTo(1_000_000_010L);
        assertEquals(List.of(1_000_000_003L), firedAt);
    }

    @Test
    default void advanceToThePastIsRejected() {
        TickTimer timer = newTimer();
        timer.advanceTo(5);
        assertThrows(IllegalArgumentException.class, () -> timer.advanceTo(4));
        assertDoesNotThrow(() -> timer.advanceTo(5), "advancing to now is a no-op");
    }

    @Test
    default void cancelAllReturnsEveryLiveTaskAndRunsNone() {
        TickTimer timer = newTimer();
        Runnable a = () -> { throw new AssertionError("a ran"); };
        Runnable b = () -> { throw new AssertionError("b ran"); };
        Runnable c = () -> { throw new AssertionError("c ran"); };
        Timeout ta = timer.schedule(a, 2);
        timer.schedule(b, 7);
        timer.schedule(c, 7).cancel();
        Set<Runnable> unrun = new HashSet<>(timer.cancelAll());
        assertEquals(Set.of(a, b), unrun);
        assertTrue(ta.isCancelled());
        assertEquals(0, timer.pending());
        timer.advanceTo(20);
    }

    @Test
    default void aTaskMayCancelAllIncludingTasksDueOnTheSameTick() {
        TickTimer timer = newTimer();
        List<Runnable> unrun = new ArrayList<>();
        Runnable sameTick = () -> { throw new AssertionError("ran after cancelAll"); };
        Runnable later = () -> { throw new AssertionError("ran after cancelAll"); };
        timer.schedule(() -> unrun.addAll(timer.cancelAll()), 1);
        Timeout t = timer.schedule(sameTick, 1);
        timer.schedule(later, 2);
        timer.advanceTo(3);
        assertEquals(Set.of(sameTick, later), new HashSet<>(unrun));
        assertEquals(2, unrun.size());
        assertTrue(t.isCancelled());
        assertEquals(0, timer.pending());
    }

    @Test
    default void theEngineIsReusableAfterCancelAll() {
        TickTimer timer = newTimer();
        timer.schedule(() -> { }, 5);
        timer.cancelAll();
        Runnable task = () -> { };
        Timeout t = timer.schedule(task, 2);
        timer.advanceTo(2);
        assertTrue(t.isExpired());
        assertSame(0, timer.pending());
    }

    @Test
    default void manyTimersOnManyTicks() {
        TickTimer timer = newTimer();
        int[] fired = new int[16];
        for (int i = 0; i < 10_000; i++) {
            int delay = 1 + i % 15;
            timer.schedule(() -> fired[delay]++, delay);
        }
        timer.advanceTo(15);
        for (int delay = 1; delay <= 15; delay++) {
            assertTrue(fired[delay] > 600, "delay " + delay);
        }
        assertEquals(0, timer.pending());
    }
}
