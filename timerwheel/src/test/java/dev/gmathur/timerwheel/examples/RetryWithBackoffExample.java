package dev.gmathur.timerwheel.examples;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.gmathur.timerwheel.ManualWheelTimer;
import dev.gmathur.timerwheel.WheelTimer;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.Test;

/**
 * Use case: retry a flaky operation with exponential backoff.
 *
 * <p>The waiting is done by the timer, not by a sleeping thread, so a thousand operations backing off
 * at once cost a thousand small objects in a wheel rather than a thousand blocked threads. Each retry
 * schedules the next one from inside a timer task, which the timer explicitly supports.
 */
class RetryWithBackoffExample {

    /** Tries {@code attempt} up to {@code maxAttempts} times, doubling the wait after each failure. */
    static CompletableFuture<Integer> retry(WheelTimer timer, BooleanSupplier attempt, Duration firstWait,
            int maxAttempts) {
        var result = new CompletableFuture<Integer>();
        new Object() {
            void run(int attemptNumber, Duration wait) {
                if (attempt.getAsBoolean()) {
                    result.complete(attemptNumber);
                } else if (attemptNumber == maxAttempts) {
                    result.completeExceptionally(new IllegalStateException("gave up after " + maxAttempts + " attempts"));
                } else {
                    timer.schedule(() -> run(attemptNumber + 1, wait.multipliedBy(2)), wait);
                }
            }
        }.run(1, firstWait);
        return result;
    }

    private final ManualWheelTimer timer = WheelTimer.builder().tickDuration(Duration.ofMillis(10)).buildManual();

    @Test
    void retriesAtOneTwoFourEightHundredMillis() {
        List<Long> attemptsAt = new ArrayList<>();
        var result = retry(timer, () -> {
            attemptsAt.add(timer.elapsed().toMillis());
            return attemptsAt.size() == 5; // the fifth try works
        }, Duration.ofMillis(100), 10);

        timer.advance(Duration.ofSeconds(10));
        assertEquals(List.of(0L, 100L, 300L, 700L, 1_500L), attemptsAt);
        assertEquals(5, result.join());
    }

    @Test
    void givesUpAfterTheLastAttempt() {
        int[] tries = {0};
        var result = retry(timer, () -> ++tries[0] < 0, Duration.ofMillis(50), 3);
        timer.advance(Duration.ofSeconds(5));
        assertEquals(3, tries[0]);
        assertTrue(result.isCompletedExceptionally());
        assertEquals(0, timer.pending());
    }
}
