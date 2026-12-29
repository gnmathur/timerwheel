package dev.gmathur.timerwheel.examples;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.gmathur.timerwheel.ManualWheelTimer;
import dev.gmathur.timerwheel.Timeout;
import dev.gmathur.timerwheel.WheelTimer;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * Use case: close connections that have gone quiet.
 *
 * <p>Every read or write pushes the idle deadline back, which means one cancel and one schedule per
 * I/O event. With a heap that is two O(log n) operations on the hot path; with a wheel it is two
 * pointer swaps.
 */
class IdleConnectionExample {

    static final class Connection {
        private final String name;
        private final WheelTimer timer;
        private final Duration idleLimit;
        private final List<String> events;
        private Timeout idleTimeout;
        private boolean open = true;

        Connection(String name, WheelTimer timer, Duration idleLimit, List<String> events) {
            this.name = name;
            this.timer = timer;
            this.idleLimit = idleLimit;
            this.events = events;
            armIdleTimer();
        }

        /** Called on every read and write. */
        void onActivity() {
            idleTimeout.cancel();
            armIdleTimer();
        }

        private void armIdleTimer() {
            idleTimeout = timer.schedule(this::closeIdle, idleLimit);
        }

        private void closeIdle() {
            open = false;
            events.add(name + " closed as idle");
        }

        boolean isOpen() {
            return open;
        }
    }

    private final ManualWheelTimer timer = WheelTimer.builder().tickDuration(Duration.ofMillis(100)).buildManual();
    private final List<String> events = new ArrayList<>();

    @Test
    void aBusyConnectionStaysOpenAndAQuietOneIsClosed() {
        var busy = new Connection("busy", timer, Duration.ofSeconds(30), events);
        var quiet = new Connection("quiet", timer, Duration.ofSeconds(30), events);

        for (int second = 0; second < 120; second++) {
            timer.advance(Duration.ofSeconds(1));
            busy.onActivity();
        }

        assertTrue(busy.isOpen());
        assertFalse(quiet.isOpen());
        assertEquals(List.of("quiet closed as idle"), events);
        assertEquals(1, timer.pending(), "only the busy connection's idle timer is left");
    }

    @Test
    void theIdleClockRestartsOnEveryEvent() {
        var connection = new Connection("c", timer, Duration.ofSeconds(10), events);
        timer.advance(Duration.ofSeconds(9));
        connection.onActivity();
        timer.advance(Duration.ofSeconds(9));
        assertTrue(connection.isOpen(), "18 s old, but only 9 s idle");
        timer.advance(Duration.ofMillis(900));
        assertTrue(connection.isOpen(), "9.9 s idle");
        timer.advance(Duration.ofMillis(100));
        assertFalse(connection.isOpen(), "10 s idle");
    }
}
