package dev.gmathur.timerwheel;

/**
 * A handle to one scheduled task, returned by {@link TickTimer#schedule} and
 * {@link WheelTimer#schedule}.
 *
 * <p>A timeout ends in exactly one of two states: it is either cancelled or expired, never both.
 * {@link #cancel()} reports who won if a cancel races with expiry.
 */
public interface Timeout {

    /**
     * Stops the task from running.
     *
     * @return {@code true} if this call cancelled the task, {@code false} if it had already run (or
     *         been handed over to run) or had already been cancelled
     */
    boolean cancel();

    /** Whether the task was cancelled before it ran. */
    boolean isCancelled();

    /** Whether the task's deadline arrived and it was handed over to run. */
    boolean isExpired();
}
