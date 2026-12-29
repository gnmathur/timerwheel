package dev.gmathur.timerwheel;

import java.lang.System.Logger.Level;
import java.util.Objects;
import java.util.function.Consumer;

/** How every timer runs tasks: a failing task is reported, and the clock keeps going. */
final class Tasks {

    private static final System.Logger LOGGER = System.getLogger("dev.gmathur.timerwheel");

    /**
     * The default error handler. It goes through {@link System.Logger} so the library forces no
     * logging framework on its users, while applications can still route it anywhere.
     */
    static final Consumer<Throwable> LOG_ERRORS =
            error -> LOGGER.log(Level.ERROR, "A timer task threw an exception", error);

    /**
     * Runs {@code task}, passing anything it throws to {@code onError}.
     *
     * <p>Design note: we catch {@link Throwable}, not just {@link Exception}. A scheduler runs other
     * people's code, and that code can fail in any way, including with an {@link Error}. One bad task
     * must never kill the thread that every other timer depends on. Netty makes the same choice.
     */
    static void runSafely(Runnable task, Consumer<? super Throwable> onError) {
        try {
            task.run();
        } catch (Throwable error) {
            try {
                onError.accept(error);
            } catch (RuntimeException | AssertionError handlerFailure) {
                // A broken error handler is a programming error in the caller; surface it.
                throw handlerFailure;
            } catch (Throwable ignored) {
                // Nothing sensible left to do.
            }
        }
    }

    static int requirePowerOfTwo(int wheelSize) {
        if (wheelSize < 2 || Integer.bitCount(wheelSize) != 1) {
            throw new IllegalArgumentException(
                    "wheelSize must be a power of two of at least 2, got " + wheelSize);
        }
        return wheelSize;
    }

    static Runnable requireTask(Runnable task) {
        return Objects.requireNonNull(task, "task");
    }

    /** {@code now + delay}, rejecting delays below 1 and deadlines past {@link Long#MAX_VALUE}. */
    static long deadline(long now, long delayTicks) {
        if (delayTicks < 1) {
            throw new IllegalArgumentException("delayTicks must be at least 1, got " + delayTicks);
        }
        if (delayTicks > Long.MAX_VALUE - now) {
            throw new IllegalArgumentException("delayTicks " + delayTicks + " overflows the clock at tick " + now);
        }
        return now + delayTicks;
    }

    private Tasks() {
    }
}
