package dev.gmathur.timerwheel;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;
import org.junit.jupiter.api.Test;

class HierarchicalWheelTimerTest implements UnboundedDelayContract {

    @Override
    public TickTimer newTimer(Consumer<? super Throwable> onError) {
        return TickTimer.hierarchicalWheel(4, onError); // tiny levels, so most tests cascade
    }

    @Test
    void timerDueExactlyOnALevelBoundary() {
        // On a 4-slot hierarchy tick 16 is where level 2 hands down to level 1 and level 0 at once.
        TickTimer timer = TickTimer.hierarchicalWheel(4);
        List<Long> firedAt = new ArrayList<>();
        for (long delay : new long[] {4, 15, 16, 17, 64}) {
            timer.schedule(() -> firedAt.add(timer.now()), delay);
        }
        timer.advanceTo(64);
        assertEquals(List.of(4L, 15L, 16L, 17L, 64L), firedAt);
    }

    @Test
    void scheduledFromATaskAcrossABoundary() {
        TickTimer timer = TickTimer.hierarchicalWheel(4);
        List<Long> firedAt = new ArrayList<>();
        timer.schedule(() -> timer.schedule(() -> firedAt.add(timer.now()), 50), 15);
        timer.advanceTo(100);
        assertEquals(List.of(65L), firedAt);
    }

    @Test
    void wheelSizeMustBeAPowerOfTwoAndAtLeastTwo() {
        assertThrows(IllegalArgumentException.class, () -> TickTimer.hierarchicalWheel(6));
        assertThrows(IllegalArgumentException.class, () -> TickTimer.hierarchicalWheel(1));
    }
}
