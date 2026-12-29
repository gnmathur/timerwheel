package dev.gmathur.timerwheel;

import java.time.Duration;

/**
 * A {@link WheelTimer} whose clock you move by hand, for fast, deterministic tests of code that
 * uses timers. Create one with {@link WheelTimer.Builder#buildManual()}.
 *
 * <pre>{@code
 * ManualWheelTimer timer = WheelTimer.builder().tickDuration(Duration.ofMillis(10)).buildManual();
 * var session = new SessionStore(timer, Duration.ofMinutes(30));
 * session.login("ada");
 * timer.advance(Duration.ofMinutes(31));   // runs every task that became due, on this thread
 * assertFalse(session.isActive("ada"));
 * }</pre>
 *
 * <p>Apart from that, it behaves exactly like the real thing: same engine, same handoff, same
 * rounding to ticks. {@code schedule} and {@code cancel} remain thread-safe; {@code advance} must
 * not be called concurrently with itself.
 */
public interface ManualWheelTimer extends WheelTimer {

    /** Moves the clock forward by {@code duration}, running every task that becomes due. */
    void advance(Duration duration);

    /**
     * Runs any work that is due now, without moving the clock. A timeout scheduled for zero delay is not
     * due yet: like every other timeout it runs on a later tick, so the clock has to move first.
     */
    default void runDue() {
        advance(Duration.ZERO);
    }

    /** How far the clock has moved since the timer was created. */
    Duration elapsed();
}
