package dev.gmathur.timerwheel;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

/**
 * The real-time layer, driven by a virtual clock. Everything except the worker thread is the same
 * code path as production: the handoff queues, the tick rounding, the stats.
 */
class ManualWheelTimerTest {

    private static final Duration TICK = Duration.ofMillis(10);

    private final List<Throwable> errors = new ArrayList<>();

    private ManualWheelTimer newTimer() {
        return WheelTimer.builder().tickDuration(TICK).onError(errors::add).buildManual();
    }

    private static Duration ms(long millis) {
        return Duration.ofMillis(millis);
    }

    @Test
    void firesOnTheFirstTickAtOrAfterTheDeadline() {
        ManualWheelTimer timer = newTimer();
        List<Duration> firedAt = new ArrayList<>();
        timer.schedule(() -> firedAt.add(timer.elapsed()), ms(25)); // rounds up to the 30 ms tick

        timer.advance(ms(29));
        assertEquals(List.of(), firedAt, "never early");
        timer.advance(ms(1));
        assertEquals(List.of(ms(30)), firedAt);
    }

    @Test
    void aDeadlineExactlyOnATickFiresOnThatTick() {
        ManualWheelTimer timer = newTimer();
        List<Duration> firedAt = new ArrayList<>();
        timer.schedule(() -> firedAt.add(timer.elapsed()), ms(40));
        timer.advance(ms(100));
        assertEquals(List.of(ms(40)), firedAt);
    }

    @Test
    void zeroDelayRunsOnTheNextTick() {
        ManualWheelTimer timer = newTimer();
        int[] runs = {0};
        timer.schedule(() -> runs[0]++, Duration.ZERO);
        timer.runDue();
        assertEquals(0, runs[0], "a pass without time moving runs nothing new");
        timer.advance(TICK);
        assertEquals(1, runs[0]);
    }

    @Test
    void scheduledBetweenTicksStillNeverFiresEarly() {
        ManualWheelTimer timer = newTimer();
        timer.advance(ms(7)); // part-way through tick 0
        List<Duration> firedAt = new ArrayList<>();
        timer.schedule(() -> firedAt.add(timer.elapsed()), ms(10)); // due at 17 ms
        timer.advance(ms(13));
        assertEquals(List.of(ms(20)), firedAt);
    }

    @Test
    void longAdvanceRunsEverythingInOrderAtItsOwnTime() {
        ManualWheelTimer timer = newTimer();
        List<String> log = new ArrayList<>();
        timer.schedule(() -> log.add("c@" + timer.elapsed().toMillis()), ms(300));
        timer.schedule(() -> log.add("a@" + timer.elapsed().toMillis()), ms(100));
        timer.schedule(() -> log.add("b@" + timer.elapsed().toMillis()), ms(200));
        timer.advance(Duration.ofSeconds(1));
        assertEquals(List.of("a@100", "b@200", "c@300"), log);
        assertEquals(Duration.ofSeconds(1), timer.elapsed());
    }

    @Test
    void aTaskCanScheduleAFollowUpThatFiresWithinTheSameAdvance() {
        ManualWheelTimer timer = newTimer();
        List<Long> firedAt = new ArrayList<>();
        timer.schedule(() -> timer.schedule(() -> firedAt.add(timer.elapsed().toMillis()), ms(50)), ms(30));
        timer.advance(ms(500));
        assertEquals(List.of(80L), firedAt);
    }

    @Test
    void cancelBeforeTheHandoff() {
        ManualWheelTimer timer = newTimer();
        int[] runs = {0};
        Timeout t = timer.schedule(() -> runs[0]++, ms(10));
        assertTrue(t.cancel()); // still in the inbox, never reached the engine
        timer.advance(ms(100));
        assertEquals(0, runs[0]);
        assertEquals(0, timer.pending());
    }

    @Test
    void cancelAfterTheHandoff() {
        ManualWheelTimer timer = newTimer();
        int[] runs = {0};
        Timeout t = timer.schedule(() -> runs[0]++, ms(50));
        timer.advance(ms(20)); // now it lives in the engine
        assertTrue(t.cancel());
        assertTrue(t.isCancelled());
        timer.advance(ms(100));
        assertEquals(0, runs[0]);
        assertFalse(t.cancel());
    }

    @Test
    void handleStates() {
        ManualWheelTimer timer = newTimer();
        Timeout t = timer.schedule(() -> { }, ms(10));
        assertFalse(t.isExpired());
        assertFalse(t.isCancelled());
        timer.advance(ms(10));
        assertTrue(t.isExpired());
        assertFalse(t.cancel());
        assertTrue(t.toString().contains("expired"), t.toString());
    }

    @Test
    void timeUnitOverload() {
        ManualWheelTimer timer = newTimer();
        int[] runs = {0};
        timer.schedule(() -> runs[0]++, 2, TimeUnit.SECONDS);
        timer.advance(ms(1_990));
        assertEquals(0, runs[0]);
        timer.advance(ms(10));
        assertEquals(1, runs[0]);
    }

    @Test
    void statsCountEverything() {
        ManualWheelTimer timer = newTimer();
        timer.schedule(() -> { }, ms(10));
        timer.schedule(() -> { }, ms(20));
        timer.schedule(() -> { }, ms(500)).cancel();
        timer.schedule(() -> { }, ms(900));
        timer.advance(ms(100));
        TimerStats stats = timer.stats();
        assertEquals(new TimerStats(4, 2, 1, 1, 10, 0), stats);
        assertEquals(1, timer.pending());
    }

    @Test
    void lagIsMeasuredWhenTheClockJumps() {
        ManualWheelTimer timer = newTimer();
        // Nothing pending, so the clock jumps 1 s in one step: the engine must catch up 100
        // ticks in one pass, and 99 of them were overdue.
        timer.advance(Duration.ofSeconds(1));
        assertEquals(99, timer.stats().maxLagTicks());
    }

    @Test
    void hugeDelaysAreAccepted() {
        ManualWheelTimer timer = newTimer();
        Timeout t = timer.schedule(() -> { }, Duration.ofDays(365 * 1000));
        Timeout forever = timer.schedule(() -> { }, Duration.ofSeconds(Long.MAX_VALUE));
        timer.advance(Duration.ofHours(1));
        assertEquals(2, timer.pending());
        assertTrue(t.cancel());
        assertTrue(forever.cancel());
    }

    @Test
    void argumentsAreChecked() {
        ManualWheelTimer timer = newTimer();
        assertThrows(NullPointerException.class, () -> timer.schedule(null, ms(1)));
        assertThrows(NullPointerException.class, () -> timer.schedule(() -> { }, null));
        assertThrows(IllegalArgumentException.class, () -> timer.schedule(() -> { }, ms(-1)));
        assertThrows(IllegalArgumentException.class, () -> timer.advance(ms(-1)));
        assertEquals(0, timer.pending());
    }

    @Test
    void builderChecksItsArguments() {
        var builder = WheelTimer.builder();
        assertThrows(IllegalArgumentException.class, () -> builder.tickDuration(Duration.ZERO));
        assertThrows(IllegalArgumentException.class, () -> builder.maxPending(0));
        assertThrows(NullPointerException.class, () -> builder.engine(null));
        assertThrows(NullPointerException.class, () -> builder.onError(null));
    }

    @Test
    void theEngineMustBeFresh() {
        TickTimer used = TickTimer.heap();
        used.advanceTo(5);
        var builder = WheelTimer.builder().engine(() -> used);
        assertThrows(IllegalArgumentException.class, builder::buildManual);
    }

    @Test
    void maxPendingRejectsTheOverflowAndRecoversAsTimersFinish() {
        ManualWheelTimer timer = WheelTimer.builder().tickDuration(TICK).maxPending(2).buildManual();
        timer.schedule(() -> { }, ms(10));
        Timeout second = timer.schedule(() -> { }, ms(20));
        assertThrows(RejectedExecutionException.class, () -> timer.schedule(() -> { }, ms(10)));
        second.cancel();
        timer.schedule(() -> { }, ms(30)); // room again
        timer.advance(ms(100));
        timer.schedule(() -> { }, ms(10));
        timer.schedule(() -> { }, ms(10));
        assertEquals(2, timer.pending());
    }

    @Test
    void failingTasksGoToTheErrorHandler() {
        ManualWheelTimer timer = newTimer();
        RuntimeException boom = new IllegalStateException("boom");
        List<String> ran = new ArrayList<>();
        timer.schedule(() -> { throw boom; }, ms(10));
        timer.schedule(() -> ran.add("next"), ms(10));
        timer.advance(ms(10));
        assertEquals(List.of(boom), errors);
        assertEquals(List.of("next"), ran);
    }

    @Test
    void anExecutorRunsTheTasksInsteadOfTheTimerThread() {
        List<Runnable> handedOff = new ArrayList<>();
        Executor collecting = handedOff::add;
        ManualWheelTimer timer = WheelTimer.builder().tickDuration(TICK).executor(collecting).buildManual();
        int[] runs = {0};
        Timeout t = timer.schedule(() -> runs[0]++, ms(10));
        timer.advance(ms(10));
        assertTrue(t.isExpired(), "expired as soon as it is handed to the executor");
        assertEquals(0, runs[0]);
        assertEquals(1, handedOff.size());
        handedOff.getFirst().run();
        assertEquals(1, runs[0]);
    }

    @Test
    void aRejectingExecutorReportsToTheErrorHandler() {
        Executor full = task -> {
            throw new RejectedExecutionException("full");
        };
        ManualWheelTimer timer = WheelTimer.builder().tickDuration(TICK).executor(full).onError(errors::add).buildManual();
        timer.schedule(() -> { }, ms(10));
        timer.advance(ms(10));
        assertEquals(1, errors.size());
        assertTrue(errors.getFirst() instanceof RejectedExecutionException);
    }

    @Test
    void stopReturnsWhatNeverRanAndRejectsNewWork() {
        ManualWheelTimer timer = newTimer();
        timer.schedule(() -> { }, ms(10));
        Timeout inEngine = timer.schedule(() -> { }, ms(500));
        timer.advance(ms(20));
        Timeout inInbox = timer.schedule(() -> { }, ms(500));

        List<Timeout> unrun = timer.stop();
        assertEquals(2, unrun.size());
        assertTrue(unrun.contains(inEngine));
        assertTrue(unrun.contains(inInbox));
        assertTrue(inEngine.isCancelled());
        assertEquals(0, timer.pending());
        assertThrows(RejectedExecutionException.class, () -> timer.schedule(() -> { }, ms(10)));
        assertEquals(List.of(), timer.stop(), "stop is idempotent");
        timer.advance(ms(1_000)); // harmless after stop
    }

    @Test
    void closeIsStop() {
        Timeout t;
        try (ManualWheelTimer timer = newTimer()) {
            t = timer.schedule(() -> { }, ms(10));
        }
        assertTrue(t.isCancelled());
    }

    @Test
    void stopFromInsideATaskIsRefused() {
        ManualWheelTimer timer = newTimer();
        timer.schedule(timer::stop, ms(10));
        timer.advance(ms(10));
        assertEquals(1, errors.size());
        assertSame(IllegalStateException.class, errors.getFirst().getClass());
    }

    static Stream<Supplier<TickTimer>> engines() {
        return Stream.of(TickTimer::heap, () -> TickTimer.hashedWheel(512), () -> TickTimer.hierarchicalWheel(64),
                () -> TickTimer.hierarchicalWheel(4));
    }

    @ParameterizedTest
    @MethodSource("engines")
    void anyUnboundedEngineCanSitBehindTheRealTimeLayer(Supplier<TickTimer> engine) {
        ManualWheelTimer timer = WheelTimer.builder().tickDuration(ms(1)).engine(engine).buildManual();
        List<Long> firedAt = new ArrayList<>();
        for (long delay : new long[] {1, 999, 5, 65_536, 300}) {
            timer.schedule(() -> firedAt.add(timer.elapsed().toMillis()), ms(delay));
        }
        timer.advance(Duration.ofMinutes(2));
        assertEquals(List.of(1L, 5L, 300L, 999L, 65_536L), firedAt);
    }
}
