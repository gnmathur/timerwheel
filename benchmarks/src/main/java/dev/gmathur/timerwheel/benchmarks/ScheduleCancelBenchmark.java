package dev.gmathur.timerwheel.benchmarks;

import dev.gmathur.timerwheel.TickTimer;
import dev.gmathur.timerwheel.Timeout;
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
import org.openjdk.jmh.annotations.TearDown;
import org.openjdk.jmh.annotations.Warmup;

/**
 * The timeout workload: schedule a timer and cancel it before it fires, with {@code pending} other
 * timers already in the engine. This is what a server does for every request it answers in time.
 *
 * <p>The clock moves on by one tick every {@link #OPS_PER_TICK} operations, like a server that handles
 * about 128 thousand requests a second with a 1 ms tick. The score therefore includes 1/128 of a
 * tick. The heap needs this: it cancels lazily, so a cancelled entry leaves only when the clock
 * reaches its deadline. With a clock that stands still, dead entries would pile up until the JVM ran
 * out of memory. With a moving clock their number settles at about 1.9 million (128 a tick, for an
 * average delay of 15,000 ticks), and the score includes the cost of discarding them. The wheels
 * unlink a cancelled timer at once and carry no dead entries.
 */
@State(Scope.Thread)
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.NANOSECONDS)
@Warmup(iterations = 3, time = 1)
@Measurement(iterations = 5, time = 1)
@Fork(1)
public class ScheduleCancelBenchmark {

    @Param({"HEAP", "HASHED_WHEEL", "HIERARCHICAL_WHEEL"})
    public Engines engine;

    @Param({"1000", "100000", "1000000"})
    public int pending;

    private static final Runnable NOTHING = () -> { };
    private static final int RING = 1 << 16;
    /** Schedule-and-cancel pairs per tick. A power of two, so the check is a bit mask. */
    private static final int OPS_PER_TICK = 1 << 7;

    private TickTimer timer;
    private Runnable longLived;
    private final long[] delays = new long[RING];
    private int next;

    @Setup(Level.Trial)
    public void setUp() {
        timer = engine.create();
        SplittableRandom random = new SplittableRandom(42);
        // When a long-lived timer fires it puts itself back, so the population stays at `pending`.
        longLived = () -> timer.schedule(longLived, 1_000_000);
        for (int i = 0; i < pending; i++) {
            timer.schedule(longLived, random.nextLong(1_000, 1_000_000));
        }
        for (int i = 0; i < RING; i++) {
            delays[i] = random.nextLong(1, 30_000); // like 30 s of 1 ms ticks
        }
    }

    @TearDown(Level.Trial)
    public void checkPopulation() {
        if (timer.pending() != pending) {
            throw new IllegalStateException("expected " + pending + " pending, got " + timer.pending());
        }
    }

    @Benchmark
    public boolean scheduleThenCancel() {
        int operation = next++;
        if ((operation & (OPS_PER_TICK - 1)) == 0) {
            timer.tick();
        }
        Timeout timeout = timer.schedule(NOTHING, delays[operation & (RING - 1)]);
        return timeout.cancel();
    }
}
