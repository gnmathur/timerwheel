package dev.gmathur.timerwheel;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;
import org.junit.jupiter.api.Test;

class SimpleWheelTimerTest implements TickTimerContract {

    @Override
    public TickTimer newTimer(Consumer<? super Throwable> onError) {
        return TickTimer.wheel(16, onError);
    }

    @Test
    void longestDelayIsOneLessThanTheWheelSize() {
        TickTimer timer = TickTimer.wheel(16);
        List<Long> firedAt = new ArrayList<>();
        timer.schedule(() -> firedAt.add(timer.now()), 15);
        timer.advanceTo(15);
        assertEquals(List.of(15L), firedAt);
        assertThrows(IllegalArgumentException.class, () -> timer.schedule(() -> { }, 16));
    }

    @Test
    void wheelSizeMustBeAPowerOfTwo() {
        assertThrows(IllegalArgumentException.class, () -> TickTimer.wheel(10));
        assertThrows(IllegalArgumentException.class, () -> TickTimer.wheel(0));
        assertThrows(IllegalArgumentException.class, () -> TickTimer.wheel(-8));
    }

    @Test
    void wrapsAroundTheWheelManyTimes() {
        TickTimer timer = TickTimer.wheel(4);
        List<Long> firedAt = new ArrayList<>();
        for (int lap = 0; lap < 100; lap++) {
            timer.schedule(() -> firedAt.add(timer.now()), 3);
            timer.advanceTo(timer.now() + 3);
        }
        assertEquals(100, firedAt.size());
        assertEquals(300L, firedAt.getLast());
    }
}
