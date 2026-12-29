/**
 * Timer wheels for Java 21.
 *
 * <p>Two layers, deliberately separate:
 * <ul>
 *   <li>{@link dev.gmathur.timerwheel.TickTimer}: single-threaded timer <em>engines</em> driven by an
 *       explicit tick counter. Pure data structures with no threads and no clocks, so they are easy to
 *       reason about and to test deterministically.</li>
 *   <li>{@link dev.gmathur.timerwheel.WheelTimer}: a thread-safe, real-time timer that owns a worker
 *       thread and a clock, and drives any engine.</li>
 * </ul>
 *
 * <p>Only the API package is exported. Every implementation class is package-private, so callers
 * can only reach it through the static factories, and we can change it freely.
 */
module dev.gmathur.timerwheel {
    exports dev.gmathur.timerwheel;
}
