package dev.gmathur.timerwheel.examples;

import static org.junit.jupiter.api.Assertions.assertEquals;

import dev.gmathur.timerwheel.ManualWheelTimer;
import dev.gmathur.timerwheel.Timeout;
import dev.gmathur.timerwheel.WheelTimer;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;
import org.junit.jupiter.api.Test;

/**
 * Use case: debounce a noisy stream of events, acting only once things go quiet.
 *
 * <p>Think "save the document 500 ms after the user stops typing" or "reload config once the burst
 * of file-change events is over". Each new event cancels the pending action and schedules a fresh
 * one, so only the last event of a burst gets through.
 */
class DebounceExample {

    static final class Debouncer<T> {
        private final WheelTimer timer;
        private final Duration quietPeriod;
        private final Consumer<T> action;
        private Timeout pending;

        Debouncer(WheelTimer timer, Duration quietPeriod, Consumer<T> action) {
            this.timer = timer;
            this.quietPeriod = quietPeriod;
            this.action = action;
        }

        void accept(T value) {
            if (pending != null) {
                pending.cancel();
            }
            pending = timer.schedule(() -> action.accept(value), quietPeriod);
        }
    }

    @Test
    void onlyTheLastEventOfEachBurstGetsThrough() {
        ManualWheelTimer timer = WheelTimer.builder().tickDuration(Duration.ofMillis(10)).buildManual();
        List<String> saved = new ArrayList<>();
        var autosave = new Debouncer<String>(timer, Duration.ofMillis(500), saved::add);

        for (String text : List.of("h", "he", "hel", "hell", "hello")) { // typing fast
            autosave.accept(text);
            timer.advance(Duration.ofMillis(120));
        }
        timer.advance(Duration.ofSeconds(1)); // the user pauses
        autosave.accept("hello!");
        timer.advance(Duration.ofSeconds(1));

        assertEquals(List.of("hello", "hello!"), saved);
        assertEquals(4, timer.stats().cancelled(), "four keystrokes were superseded");
    }
}
