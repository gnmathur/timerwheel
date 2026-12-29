package dev.gmathur.timerwheel;

/**
 * A snapshot of a {@link WheelTimer}'s counters. Each field is read independently, so a snapshot
 * taken while other threads are busy is approximate, never torn within a field.
 *
 * @param scheduled   timeouts accepted by {@code schedule} since the timer started
 * @param expired     timeouts whose task was handed over to run
 * @param cancelled   timeouts cancelled before they ran, including those cancelled by {@code stop()}
 * @param pending     timeouts scheduled but not yet expired or cancelled
 * @param ticks       ticks processed by the engine so far
 * @param maxLagTicks the most overdue ticks the worker has had to catch up on in one go; 0 means
 *                    it always kept up, and anything above 0 means some timeouts may have fired
 *                    late, typically because of GC pauses or slow tasks
 */
public record TimerStats(long scheduled, long expired, long cancelled, long pending, long ticks, long maxLagTicks) {
}
