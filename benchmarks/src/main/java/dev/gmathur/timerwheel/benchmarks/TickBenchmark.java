package dev.gmathur.timerwheel.benchmarks;

import dev.gmathur.timerwheel.TickTimer;
import java.util.SplittableRandom;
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
import org.openjdk.jmh.annotations.Warmup;

/**
 * The cost of the clock moving on: one tick plus one expiry and one reschedule, with {@code pending}
 * long-lived timers in the engine. It shows the price each design pays per tick: the hashed wheel
 * walks every timer in the bucket to check its rounds, the hierarchical wheel cascades now and
 * then, and the heap only looks at its top.
 */
@State(Scope.Thread)
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.NANOSECONDS)
@Warmup(iterations = 3, time = 1)
@Measurement(iterations = 5, time = 1)
@Fork(1)
public class TickBenchmark {

    @Param({"HEAP", "HASHED_WHEEL", "HIERARCHICAL_WHEEL"})
    public Engines engine;

    @Param({"10000", "1000000"})
    public int pending;

    private TickTimer timer;
    private Runnable longLived;
    private Runnable everyTick;

    @Setup(Level.Trial)
    public void setUp() {
        timer = engine.create();
        SplittableRandom random = new SplittableRandom(7);
        // Long-lived timers, 17 to 33 minutes out in 1 ms ticks. They mostly sit there while we tick;
        // when one does fire it puts itself back, so the population stays at `pending`.
        longLived = () -> timer.schedule(longLived, 1_000_000);
        for (int i = 0; i < pending; i++) {
            timer.schedule(longLived, random.nextLong(1_000_000, 2_000_000));
        }
        // One timer that fires every tick and puts itself back, so each tick does real work.
        everyTick = () -> timer.schedule(everyTick, 1);
        timer.schedule(everyTick, 1);
    }

    @Benchmark
    public long tick() {
        timer.tick();
        return timer.now();
    }
}
