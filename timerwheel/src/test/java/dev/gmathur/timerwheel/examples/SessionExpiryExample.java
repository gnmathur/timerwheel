package dev.gmathur.timerwheel.examples;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.gmathur.timerwheel.ManualWheelTimer;
import dev.gmathur.timerwheel.TickTimer;
import dev.gmathur.timerwheel.Timeout;
import dev.gmathur.timerwheel.WheelTimer;
import java.time.Duration;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

/**
 * Use case: a session store whose entries expire after 30 minutes without use.
 *
 * <p>Long timeouts with coarse precision are where the hierarchical wheel shines: a one-second tick
 * is plenty for session expiry, and a 30 minute delay only cascades twice on its way down.
 */
class SessionExpiryExample {

    static final class SessionStore {
        private record Entry(String user, Timeout expiry) {
        }

        private final WheelTimer timer;
        private final Duration timeToLive;
        private final Map<String, Entry> sessions = new HashMap<>();

        SessionStore(WheelTimer timer, Duration timeToLive) {
            this.timer = timer;
            this.timeToLive = timeToLive;
        }

        void login(String id, String user) {
            sessions.put(id, new Entry(user, timer.schedule(() -> sessions.remove(id), timeToLive)));
        }

        /** Looks a session up and, like most web frameworks, slides its expiry forward. */
        String touch(String id) {
            Entry entry = sessions.get(id);
            if (entry == null) {
                return null;
            }
            entry.expiry().cancel();
            sessions.put(id, new Entry(entry.user(), timer.schedule(() -> sessions.remove(id), timeToLive)));
            return entry.user();
        }

        void logout(String id) {
            Entry entry = sessions.remove(id);
            if (entry != null) {
                entry.expiry().cancel();
            }
        }

        Set<String> ids() {
            return sessions.keySet();
        }
    }

    private final ManualWheelTimer timer = WheelTimer.builder()
            .tickDuration(Duration.ofSeconds(1))
            .engine(() -> TickTimer.hierarchicalWheel(64))
            .buildManual();
    private final SessionStore store = new SessionStore(timer, Duration.ofMinutes(30));

    @Test
    void unusedSessionsExpireAndUsedOnesLive() {
        store.login("s1", "ada");
        store.login("s2", "grace");
        store.login("s3", "linus");

        timer.advance(Duration.ofMinutes(20));
        assertEquals("ada", store.touch("s1"));
        store.logout("s3");

        timer.advance(Duration.ofMinutes(15)); // s2 is now 35 minutes idle, s1 only 15
        assertEquals(Set.of("s1"), store.ids());
        assertEquals(1, timer.pending());

        timer.advance(Duration.ofMinutes(15));
        assertTrue(store.ids().isEmpty());
        assertEquals(0, timer.pending());
    }

    @Test
    void expiryHappensOnTheSecondNotBefore() {
        store.login("s", "ada");
        timer.advance(Duration.ofMinutes(30).minusSeconds(1));
        assertTrue(store.ids().contains("s"));
        timer.advance(Duration.ofSeconds(1));
        assertFalse(store.ids().contains("s"));
    }
}
