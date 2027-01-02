package dev.gmathur.timerwheel;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Duration;
import java.util.List;
import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.RepeatedTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout.ThreadMode;

/**
 * The real worker thread and the real clock. These tests assert only what holds on a loaded CI
 * machine: lower bounds on timing ("never early") and eventual outcomes, never tight upper bounds.
 */
@org.junit.jupiter.api.Timeout(value = 30, threadMode = ThreadMode.SEPARATE_THREAD)
class RealTimeWheelTimerTest {

    @Test
    void firesAfterTheDelayOnTheWorkerThread() throws InterruptedException {
        try (WheelTimer timer = WheelTimer.builder().build()) {
            CountDownLatch fired = new CountDownLatch(1);
            AtomicReference<String> thread = new AtomicReference<>();
            long start = System.nanoTime();
            AtomicInteger elapsedMs = new AtomicInteger();
            timer.schedule(() -> {
                elapsedMs.set((int) TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start));
                thread.set(Thread.currentThread().getName());
                fired.countDown();
            }, Duration.ofMillis(50));
            assertTrue(fired.await(5, TimeUnit.SECONDS));
            assertTrue(elapsedMs.get() >= 50, "fired after " + elapsedMs.get() + " ms");
            assertTrue(thread.get().startsWith("timerwheel-"), thread.get());
        }
    }

    @Test
    void neverEarlyAcrossManyTimers() throws InterruptedException {
        try (WheelTimer timer = WheelTimer.builder().build()) {
            int count = 2_000;
            CountDownLatch done = new CountDownLatch(count);
            Queue<Long> earlyBy = new ConcurrentLinkedQueue<>();
            for (int i = 0; i < count; i++) {
                long delayNanos = TimeUnit.MILLISECONDS.toNanos(ThreadLocalRandom.current().nextInt(1, 200));
                long due = System.nanoTime() + delayNanos;
                timer.schedule(() -> {
                    long now = System.nanoTime();
                    if (now < due) {
                        earlyBy.add(due - now);
                    }
                    done.countDown();
                }, Duration.ofNanos(delayNanos));
            }
            assertTrue(done.await(10, TimeUnit.SECONDS));
            assertEquals(List.of(), List.copyOf(earlyBy));
        }
    }

    @Test
    void wakesUpFromIdleWhenWorkArrives() throws InterruptedException {
        try (WheelTimer timer = WheelTimer.builder().build()) {
            Thread.sleep(100); // let the worker park with nothing to do
            CountDownLatch fired = new CountDownLatch(1);
            timer.schedule(fired::countDown, Duration.ofMillis(5));
            assertTrue(fired.await(5, TimeUnit.SECONDS));
        }
    }

    @RepeatedTest(5)
    void manyThreadsScheduleAndCancelConcurrently() throws Exception {
        int threads = 8;
        int perThread = 5_000;
        AtomicInteger ran = new AtomicInteger();
        AtomicInteger cancelled = new AtomicInteger();
        try (WheelTimer timer = WheelTimer.builder().build();
             ExecutorService pool = Executors.newFixedThreadPool(threads)) {
            CountDownLatch go = new CountDownLatch(1);
            for (int t = 0; t < threads; t++) {
                pool.submit(() -> {
                    go.await();
                    var random = ThreadLocalRandom.current();
                    for (int i = 0; i < perThread; i++) {
                        Timeout timeout = timer.schedule(ran::incrementAndGet,
                                Duration.ofMillis(random.nextInt(0, 30)));
                        if (random.nextBoolean() && timeout.cancel()) {
                            cancelled.incrementAndGet(); // only a winning cancel counts
                        }
                    }
                    return null;
                });
            }
            go.countDown();
            pool.shutdown();
            assertTrue(pool.awaitTermination(20, TimeUnit.SECONDS));
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
            while (timer.pending() > 0 && System.nanoTime() < deadline) {
                Thread.sleep(10);
            }
            TimerStats stats = timer.stats();
            assertEquals(0, stats.pending());
            assertEquals((long) threads * perThread, stats.scheduled());
            assertEquals(cancelled.get(), stats.cancelled());
            assertEquals(ran.get(), stats.expired(), "every non-cancelled timeout ran exactly once");
            assertEquals(stats.scheduled(), stats.expired() + stats.cancelled());
        }
    }

    @Test
    void cancelRacingWithExpiryHasExactlyOneWinner() throws InterruptedException {
        try (WheelTimer timer = WheelTimer.builder().tickDuration(Duration.ofMillis(1)).build()) {
            int rounds = 2_000;
            AtomicInteger bothOrNeither = new AtomicInteger();
            CountDownLatch settled = new CountDownLatch(rounds);
            for (int i = 0; i < rounds; i++) {
                AtomicInteger ran = new AtomicInteger();
                Timeout t = timer.schedule(ran::incrementAndGet, Duration.ofMillis(1));
                Thread.onSpinWait();
                boolean cancelled = t.cancel();
                timer.schedule(() -> {
                    if (cancelled == (ran.get() == 1)) {
                        bothOrNeither.incrementAndGet();
                    }
                    settled.countDown();
                }, Duration.ofMillis(5));
            }
            assertTrue(settled.await(20, TimeUnit.SECONDS));
            assertEquals(0, bothOrNeither.get());
        }
    }

    @Test
    void stopWhileBusyCancelsTheRestAndJoinsTheWorker() throws InterruptedException {
        WheelTimer timer = WheelTimer.builder().build();
        AtomicInteger ran = new AtomicInteger();
        for (int i = 0; i < 10_000; i++) {
            timer.schedule(ran::incrementAndGet, Duration.ofMillis(i % 2 == 0 ? 1 : 60_000));
        }
        Thread.sleep(50);
        List<Timeout> unrun = timer.stop();
        int ranAtStop = ran.get();
        assertTrue(unrun.size() >= 5_000, "the long ones never ran: " + unrun.size());
        assertTrue(unrun.stream().allMatch(Timeout::isCancelled));
        assertEquals(10_000, ranAtStop + unrun.size());
        assertEquals(0, timer.pending());
        Thread.sleep(20);
        assertEquals(ranAtStop, ran.get(), "nothing runs after stop() returns");
        assertThrows(RejectedExecutionException.class, () -> timer.schedule(() -> { }, Duration.ofMillis(1)));
    }

    @Test
    void stopFromATaskOnTheWorkerIsRefused() throws InterruptedException {
        AtomicReference<Throwable> error = new AtomicReference<>();
        CountDownLatch reported = new CountDownLatch(1);
        try (WheelTimer timer = WheelTimer.builder().onError(e -> {
            error.set(e);
            reported.countDown();
        }).build()) {
            timer.schedule(timer::stop, Duration.ofMillis(1));
            assertTrue(reported.await(5, TimeUnit.SECONDS));
            assertInstanceOf(IllegalStateException.class, error.get());
            CountDownLatch stillAlive = new CountDownLatch(1);
            timer.schedule(stillAlive::countDown, Duration.ofMillis(1));
            assertTrue(stillAlive.await(5, TimeUnit.SECONDS));
        }
    }

    @Test
    void aThrowingErrorHandlerDoesNotKillTheWorker() throws InterruptedException {
        try (WheelTimer timer = WheelTimer.builder().onError(e -> {
            throw new IllegalStateException("handler is broken too");
        }).build()) {
            timer.schedule(() -> { throw new RuntimeException("task failed"); }, Duration.ofMillis(1));
            CountDownLatch after = new CountDownLatch(1);
            timer.schedule(after::countDown, Duration.ofMillis(10));
            assertTrue(after.await(5, TimeUnit.SECONDS));
        }
    }

    @Test
    void slowTasksCanBeMovedOffTheTimerThreadWithVirtualThreads() throws InterruptedException {
        try (ExecutorService virtual = Executors.newVirtualThreadPerTaskExecutor();
             WheelTimer timer = WheelTimer.builder().executor(virtual).build()) {
            int count = 200;
            CountDownLatch done = new CountDownLatch(count);
            long start = System.nanoTime();
            for (int i = 0; i < count; i++) {
                timer.schedule(() -> {
                    sleepQuietly(200); // would stall every other timer if run on the worker
                    done.countDown();
                }, Duration.ofMillis(10));
            }
            assertTrue(done.await(10, TimeUnit.SECONDS));
            long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
            assertTrue(elapsedMs < 5_000, "ran in parallel, took " + elapsedMs + " ms");
        }
    }

    @Test
    void interruptingTheWorkerDoesNotStopIt() throws InterruptedException {
        AtomicReference<Thread> worker = new AtomicReference<>();
        try (WheelTimer timer = WheelTimer.builder().threadFactory(r -> {
            Thread t = new Thread(r, "custom-worker");
            t.setDaemon(true);
            worker.set(t);
            return t;
        }).build()) {
            worker.get().interrupt();
            CountDownLatch fired = new CountDownLatch(1);
            timer.schedule(fired::countDown, Duration.ofMillis(5));
            assertTrue(fired.await(5, TimeUnit.SECONDS));
            assertFalse(timer.stats().scheduled() == 0);
        }
        assertFalse(worker.get().isAlive());
    }

    @Test
    void aRejectedTimerDoesNotKillTheWorker() throws InterruptedException {
        CountDownLatch reported = new CountDownLatch(1);
        try (WheelTimer timer = WheelTimer.builder()
                .engine(() -> TickTimer.wheel(1024))
                .onError(error -> reported.countDown())
                .build()) {
            Timeout tooLong = timer.schedule(() -> { }, Duration.ofHours(1));
            assertTrue(reported.await(5, TimeUnit.SECONDS));
            assertTrue(tooLong.isCancelled());

            CountDownLatch fired = new CountDownLatch(1);
            timer.schedule(fired::countDown, Duration.ofMillis(5));
            assertTrue(fired.await(5, TimeUnit.SECONDS));
        }
    }

    @Test
    void aFailingEngineDoesNotKillTheWorker() throws InterruptedException {
        AtomicInteger failures = new AtomicInteger(1);
        TickTimer engine = TickTimer.heap();
        TickTimer flaky = (TickTimer) java.lang.reflect.Proxy.newProxyInstance(
                TickTimer.class.getClassLoader(), new Class<?>[] {TickTimer.class}, (proxy, method, args) -> {
                    if (method.getName().equals("advanceTo") && engine.pending() > 0
                            && failures.getAndDecrement() > 0) {
                        throw new IllegalStateException("engine failure");
                    }
                    return method.invoke(engine, args);
                });
        Queue<Throwable> errors = new ConcurrentLinkedQueue<>();
        try (WheelTimer timer = WheelTimer.builder().engine(() -> flaky).onError(errors::add).build()) {
            CountDownLatch fired = new CountDownLatch(1);
            timer.schedule(fired::countDown, Duration.ofMillis(5));
            assertTrue(fired.await(5, TimeUnit.SECONDS));
        }
        assertEquals(1, errors.size());
        assertInstanceOf(IllegalStateException.class, errors.peek());
    }

    @Test
    void aCoarseTickDoesNotLetTheBacklogBuildUp() throws InterruptedException {
        // The next tick is an hour away, so only the backlog itself can get the worker to clear it.
        try (WheelTimer timer = WheelTimer.builder().tickDuration(Duration.ofHours(1)).build()) {
            timer.schedule(() -> { }, Duration.ofHours(5));
            for (int i = 0; i < 100_000; i++) {
                timer.schedule(() -> { }, Duration.ofHours(5)).cancel();
            }
            RealTimeWheelTimer impl = (RealTimeWheelTimer) timer;
            for (int i = 0; i < 500 && impl.backlog() >= RealTimeWheelTimer.WAKE_EVERY; i++) {
                Thread.sleep(10);
            }
            assertTrue(impl.backlog() < RealTimeWheelTimer.WAKE_EVERY, "backlog " + impl.backlog());
        }
    }

    @Test
    void aCustomClockDrivesTheTimer() throws InterruptedException {
        // A clock running 1000x fast: a one-minute timeout fires in about 60 ms of real time.
        long origin = System.nanoTime();
        NanoClock fast = () -> origin + (System.nanoTime() - origin) * 1_000;
        try (WheelTimer timer = WheelTimer.builder().clock(fast).build()) {
            CountDownLatch fired = new CountDownLatch(1);
            timer.schedule(fired::countDown, Duration.ofMinutes(1));
            assertTrue(fired.await(5, TimeUnit.SECONDS));
        }
    }

    private static void sleepQuietly(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
