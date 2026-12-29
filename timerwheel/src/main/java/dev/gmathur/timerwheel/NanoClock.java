package dev.gmathur.timerwheel;

/**
 * A monotonic source of nanoseconds, like {@link System#nanoTime()}: only differences between two
 * readings mean anything, and the values may be negative.
 *
 * <p>It exists so the clock is a dependency that can be swapped, which is what lets
 * {@link ManualWheelTimer} drive time by hand in tests.
 */
@FunctionalInterface
public interface NanoClock {

    /** The current reading, in nanoseconds. */
    long nanoTime();

    /** The system clock, {@link System#nanoTime()}. */
    static NanoClock system() {
        return System::nanoTime;
    }
}
