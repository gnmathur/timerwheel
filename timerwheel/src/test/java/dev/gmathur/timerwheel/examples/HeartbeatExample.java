package dev.gmathur.timerwheel.examples;

import static org.junit.jupiter.api.Assertions.assertEquals;

import dev.gmathur.timerwheel.ManualWheelTimer;
import dev.gmathur.timerwheel.Timeout;
import dev.gmathur.timerwheel.WheelTimer;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * Use case: send a heartbeat every second, and declare a peer dead when its heartbeats stop.
 *
 * <p>The timer has no "repeat" option on purpose: a periodic job is a task that schedules its next
 * run. That keeps the API small and makes the stopping condition ordinary code.
 */
class HeartbeatExample {

    static final class Peer {
        private final WheelTimer timer;
        private final Duration deadAfter;
        private final List<String> log;
        private Timeout failureDetector;

        Peer(WheelTimer timer, Duration deadAfter, List<String> log) {
            this.timer = timer;
            this.deadAfter = deadAfter;
            this.log = log;
            onHeartbeat();
        }

        void onHeartbeat() {
            if (failureDetector != null) {
                failureDetector.cancel();
            }
            failureDetector = timer.schedule(() -> log.add("peer declared dead"), deadAfter);
        }
    }

    @Test
    void heartbeatsKeepThePeerAliveUntilTheyStop() {
        ManualWheelTimer timer = WheelTimer.builder().tickDuration(Duration.ofMillis(50)).buildManual();
        List<String> log = new ArrayList<>();
        Peer peer = new Peer(timer, Duration.ofSeconds(3), log);

        int[] beatsLeft = {10}; // the sender crashes after ten beats
        Runnable[] beat = new Runnable[1];
        beat[0] = () -> {
            log.add("beat at " + timer.elapsed().toSeconds() + " s");
            peer.onHeartbeat();
            if (--beatsLeft[0] > 0) {
                timer.schedule(beat[0], Duration.ofSeconds(1));
            }
        };
        timer.schedule(beat[0], Duration.ofSeconds(1));

        timer.advance(Duration.ofSeconds(20));
        assertEquals(11, log.size());
        assertEquals("beat at 1 s", log.getFirst());
        assertEquals("beat at 10 s", log.get(9));
        assertEquals("peer declared dead", log.getLast());
        assertEquals(0, timer.pending());
    }
}
