package dev.gmathur.timerwheel.examples;

import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.gmathur.timerwheel.TickTimer;
import dev.gmathur.timerwheel.WheelTimer;
import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;

/** Use case: the timer as an application would really set it up, with a real clock and thread. */
class RealClockExample {

    @Test
    void typicalProductionSetup() throws InterruptedException {
        try (var workers = Executors.newVirtualThreadPerTaskExecutor();
             WheelTimer timer = WheelTimer.builder()
                     .tickDuration(Duration.ofMillis(10))               // precision you need, no finer
                     .engine(() -> TickTimer.hierarchicalWheel(64))     // the default, shown for clarity
                     .executor(workers)                                 // keep the timer thread free
                     .maxPending(1_000_000)                             // back-pressure instead of OOM
                     .onError(error -> System.err.println("timer task failed: " + error))
                     .build()) {

            CountDownLatch done = new CountDownLatch(3);
            timer.schedule(done::countDown, Duration.ofMillis(20));
            timer.schedule(done::countDown, 40, TimeUnit.MILLISECONDS);
            timer.schedule(done::countDown, Duration.ofMillis(60));
            assertTrue(done.await(5, TimeUnit.SECONDS));
        } // close() stops the worker and returns once it has exited
    }
}
