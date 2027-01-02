package dev.gmathur.timerwheel;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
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
}
