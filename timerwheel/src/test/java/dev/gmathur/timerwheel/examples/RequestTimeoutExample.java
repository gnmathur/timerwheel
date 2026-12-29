package dev.gmathur.timerwheel.examples;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.gmathur.timerwheel.ManualWheelTimer;
import dev.gmathur.timerwheel.Timeout;
import dev.gmathur.timerwheel.WheelTimer;
import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeoutException;
import org.junit.jupiter.api.Test;

/**
 * Use case: give every outgoing request a deadline.
 *
 * <p>This is the job timer wheels were made for. A busy server has many thousands of requests in
 * flight, and almost every one of them finishes long before its timeout, so the timer is cancelled
 * far more often than it fires. O(1) schedule and cancel is exactly what that workload wants.
 */
class RequestTimeoutExample {

    /** Fails {@code request} with a {@link TimeoutException} unless it completes within {@code limit}. */
    static <T> CompletableFuture<T> withTimeout(WheelTimer timer, CompletableFuture<T> request, Duration limit) {
        Timeout timeout = timer.schedule(
                () -> request.completeExceptionally(new TimeoutException("no answer within " + limit)), limit);
        // When the request finishes first, cancel the timer so the wheel forgets it right away.
        request.whenComplete((result, error) -> timeout.cancel());
        return request;
    }

    private final ManualWheelTimer timer = WheelTimer.builder().tickDuration(Duration.ofMillis(10)).buildManual();

    @Test
    void aFastAnswerWinsAndTheTimerIsCancelled() throws Exception {
        var request = withTimeout(timer, new CompletableFuture<String>(), Duration.ofSeconds(2));
        timer.advance(Duration.ofMillis(300));
        request.complete("200 OK");

        assertEquals("200 OK", request.get());
        assertEquals(0, timer.pending(), "the timeout was cancelled, not left to fire");
        assertEquals(1, timer.stats().cancelled());
    }

    @Test
    void aSlowAnswerTimesOut() {
        var request = withTimeout(timer, new CompletableFuture<String>(), Duration.ofSeconds(2));
        timer.advance(Duration.ofMillis(1_990));
        assertFalse(request.isDone());

        timer.advance(Duration.ofMillis(10));
        assertTrue(request.isCompletedExceptionally());
        var failure = org.junit.jupiter.api.Assertions.assertThrows(ExecutionException.class, request::get);
        assertInstanceOf(TimeoutException.class, failure.getCause());
        assertFalse(request.complete("too late"), "a late answer is ignored");
    }

    @Test
    void tenThousandRequestsInFlight() {
        int answered = 0;
        var requests = new java.util.ArrayList<CompletableFuture<Integer>>();
        for (int i = 0; i < 10_000; i++) {
            requests.add(withTimeout(timer, new CompletableFuture<>(), Duration.ofSeconds(1)));
        }
        timer.advance(Duration.ofMillis(500));
        for (int i = 0; i < requests.size(); i += 100) { // 99% answer in time
            for (int j = i; j < i + 99; j++) {
                requests.get(j).complete(j);
                answered++;
            }
        }
        timer.advance(Duration.ofMillis(500));

        long timedOut = requests.stream().filter(CompletableFuture::isCompletedExceptionally).count();
        assertEquals(9_900, answered);
        assertEquals(100, timedOut);
        assertEquals(0, timer.pending());
    }
}
