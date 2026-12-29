package dev.gmathur.timerwheel.benchmarks;

import dev.gmathur.timerwheel.TickTimer;
import dev.gmathur.timerwheel.Timeout;
import dev.gmathur.timerwheel.WheelTimer;
import java.time.Duration;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import org.openjdk.jmh.annotations.Benchmark;
import org.openjdk.jmh.annotations.BenchmarkMode;
import org.openjdk.jmh.annotations.Fork;
import org.openjdk.jmh.annotations.Level;
import org.openjdk.jmh.annotations.Measurement;
import org.openjdk.jmh.annotations.Mode;
import org.openjdk.jmh.annotations.OutputTimeUnit;
import org.openjdk.jmh.annotations.Param;
import org.openjdk.jmh.annotations.Scope;
import org.openjdk.jmh.annotations.Setup;
import org.openjdk.jmh.annotations.State;
import org.openjdk.jmh.annotations.TearDown;
import org.openjdk.jmh.annotations.Threads;
import org.openjdk.jmh.annotations.Warmup;

/**
 * The thread-safe layer under contention: 4 threads scheduling and cancelling request timeouts at
 * once, against the JDK's {@link ScheduledThreadPoolExecutor}, whose single lock-protected heap is
 * the usual alternative. {@code background} is how many long-lived timers are already waiting:
 * with none, the executor's heap stays tiny and its O(log n) is nearly free; with many, it is not.
 */
@State(Scope.Benchmark)
@BenchmarkMode(Mode.Throughput)
@OutputTimeUnit(TimeUnit.MICROSECONDS)
@Warmup(iterations = 3, time = 2)
@Measurement(iterations = 5, time = 2)
@Threads(4)
@Fork(1)
public class WheelTimerVsScheduledExecutorBenchmark {

    @Param({"WHEEL_TIMER", "SCHEDULED_EXECUTOR"})
    public String implementation;

    @Param({"0", "1000000"})
    public int background;

    private static final Runnable NOTHING = () -> { };

    private WheelTimer wheelTimer;
    private ScheduledThreadPoolExecutor executor;

    @Setup(Level.Trial)
    public void setUp() {
        if (implementation.equals("WHEEL_TIMER")) {
            wheelTimer = WheelTimer.builder()
                    .tickDuration(Duration.ofMillis(1))
                    .engine(() -> TickTimer.hierarchicalWheel(64))
                    .build();
        } else {
            executor = new ScheduledThreadPoolExecutor(1);
            executor.setRemoveOnCancelPolicy(true); // otherwise cancelled tasks pile up in the heap
        }
        for (int i = 0; i < background; i++) {
            long delayMs = 3_600_000 + i; // an hour out: they wait for the whole run
            if (wheelTimer != null) {
                wheelTimer.schedule(NOTHING, Duration.ofMillis(delayMs));
            } else {
                executor.schedule(NOTHING, delayMs, TimeUnit.MILLISECONDS);
            }
        }
    }

    @TearDown(Level.Trial)
    public void tearDown() {
        if (wheelTimer != null) {
            wheelTimer.stop();
        }
        if (executor != null) {
            executor.shutdownNow();
        }
    }

    @Benchmark
    public boolean scheduleThenCancel() {
        long delayMs = ThreadLocalRandom.current().nextLong(1_000, 30_000);
        if (wheelTimer != null) {
            Timeout timeout = wheelTimer.schedule(NOTHING, Duration.ofMillis(delayMs));
            return timeout.cancel();
        }
        ScheduledFuture<?> future = executor.schedule(NOTHING, delayMs, TimeUnit.MILLISECONDS);
        return future.cancel(false);
    }
}
