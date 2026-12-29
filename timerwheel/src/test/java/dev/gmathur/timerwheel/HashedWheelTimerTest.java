package dev.gmathur.timerwheel;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;
import org.junit.jupiter.api.Test;

class HashedWheelTimerTest implements UnboundedDelayContract {

    @Override
    public TickTimer newTimer(Consumer<? super Throwable> onError) {
        return TickTimer.hashedWheel(8, onError); // small, so most tests exercise rounds
    }

    @Test
    void timersInTheSameBucketWithDifferentRounds() {
        // 3, 11 and 19 all hash to bucket 3 on an 8-slot wheel; they differ only in rounds.
        TickTimer timer = TickTimer.hashedWheel(8);
        List<Long> firedAt = new ArrayList<>();
        for (long delay : new long[] {19, 3, 11}) {
            timer.schedule(() -> firedAt.add(timer.now()), delay);
        }
        timer.advanceTo(19);
        assertEquals(List.of(3L, 11L, 19L), firedAt);
    }

    @Test
    void delayOfExactlyOneLapAndOneMore() {
        TickTimer timer = TickTimer.hashedWheel(8);
        List<Long> firedAt = new ArrayList<>();
        timer.schedule(() -> firedAt.add(timer.now()), 8);
        timer.schedule(() -> firedAt.add(timer.now()), 9);
        timer.schedule(() -> firedAt.add(timer.now()), 16);
        timer.advanceTo(16);
        assertEquals(List.of(8L, 9L, 16L), firedAt);
    }

    @Test
    void wheelSizeMustBeAPowerOfTwo() {
        assertThrows(IllegalArgumentException.class, () -> TickTimer.hashedWheel(12));
    }
}
