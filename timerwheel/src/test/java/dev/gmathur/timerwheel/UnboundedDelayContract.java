package dev.gmathur.timerwheel;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * Extra promises of the engines with no delay limit (heap, hashed wheel, hierarchical wheel):
 * any delay works as long as the deadline fits in a {@code long}.
 */
interface UnboundedDelayContract extends TickTimerContract {

    @Test
    default void delaysFarBeyondTheWheelSize() {
        TickTimer timer = newTimer();
        List<Long> firedAt = new ArrayList<>();
        for (long delay : new long[] {17, 64, 65, 255, 256, 257, 4096, 4097, 100_000}) {
            timer.schedule(() -> firedAt.add(timer.now()), delay);
        }
        timer.advanceTo(100_000);
        assertEquals(List.of(17L, 64L, 65L, 255L, 256L, 257L, 4096L, 4097L, 100_000L), firedAt);
    }

    @Test
    default void longDelayDoesNotFireOnEarlierLaps() {
        TickTimer timer = newTimer();
        List<Long> firedAt = new ArrayList<>();
        timer.schedule(() -> firedAt.add(timer.now()), 1_000);
        timer.schedule(() -> { }, 10); // keep the engine from skipping ahead
        for (int i = 0; i < 999; i++) {
            timer.tick();
        }
        assertEquals(List.of(), firedAt);
        timer.tick();
        assertEquals(List.of(1_000L), firedAt);
    }

    @Test
    default void fifoHoldsForLongDelaysScheduledAtDifferentTimes() {
        // The two land on the same tick but travel different paths: one placed far out, the other
        // placed later and closer. Order must still follow schedule order.
        TickTimer timer = newTimer();
        List<String> order = new ArrayList<>();
        timer.schedule(() -> order.add("early"), 5_000);
        timer.advanceTo(4_000);
        timer.schedule(() -> order.add("late"), 1_000);
        timer.advanceTo(5_000);
        assertEquals(List.of("early", "late"), order);
    }

    @Test
    default void hugeDelayIsAcceptedAndStaysPending() {
        TickTimer timer = newTimer();
        Timeout t = timer.schedule(() -> { throw new AssertionError("ran"); }, Long.MAX_VALUE / 2);
        timer.advanceTo(1_000_000);
        assertEquals(1, timer.pending());
        assertTrue(t.cancel());
    }

    @Test
    default void farFutureTimerFiresAfterAJump() {
        TickTimer timer = newTimer();
        List<Long> firedAt = new ArrayList<>();
        timer.advanceTo(Long.MAX_VALUE - 100);
        timer.schedule(() -> firedAt.add(timer.now()), 50);
        timer.advanceTo(Long.MAX_VALUE - 40);
        assertEquals(List.of(Long.MAX_VALUE - 50), firedAt);
    }

    @Test
    default void deadlinePastTheEndOfTimeIsRejected() {
        TickTimer timer = newTimer();
        timer.advanceTo(10);
        assertThrows(IllegalArgumentException.class, () -> timer.schedule(() -> { }, Long.MAX_VALUE));
        assertEquals(0, timer.pending());
    }
}
