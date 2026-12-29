package dev.gmathur.timerwheel;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.ArrayList;
import java.util.List;
import java.util.SplittableRandom;
import java.util.function.Supplier;
import java.util.stream.Stream;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

/**
 * Runs the same random workload on a wheel and on the heap, and requires identical event logs.
 *
 * <p>Design note: the heap is simple enough to trust by reading it, so it serves as the oracle. The
 * workload mixes everything that has broken wheels in practice: delays around lap and level
 * boundaries, cancels, tasks that schedule and cancel other tasks, and jumps of the clock.
 */
class DifferentialTest {

    static Stream<Arguments> engines() {
        List<Arguments> cases = new ArrayList<>();
        for (int size : new int[] {4, 8, 64}) {
            cases.add(Arguments.of("hashedWheel(" + size + ")", (Supplier<TickTimer>) () -> TickTimer.hashedWheel(size)));
        }
        for (int size : new int[] {2, 4, 8, 64}) {
            cases.add(Arguments.of("hierarchicalWheel(" + size + ")", (Supplier<TickTimer>) () -> TickTimer.hierarchicalWheel(size)));
        }
        return cases.stream().flatMap(c -> Stream.of(1L, 2L, 3L, 42L, 2026L).map(seed ->
                Arguments.of(c.get()[0], c.get()[1], seed)));
    }

    @ParameterizedTest(name = "{0}, seed {2}")
    @MethodSource("engines")
    void behavesExactlyLikeTheHeap(String name, Supplier<TickTimer> engine, long seed) {
        assertEquals(run(TickTimer::heap, seed), run(engine, seed));
    }

    @ParameterizedTest(name = "simple wheel, seed {0}")
    @MethodSource("seeds")
    void simpleWheelBehavesLikeTheHeapWithinItsRange(long seed) {
        assertEquals(run(TickTimer::heap, seed, 255), run(() -> TickTimer.wheel(256), seed, 255));
    }

    static Stream<Long> seeds() {
        return Stream.of(7L, 8L, 9L);
    }

    private static List<String> run(Supplier<TickTimer> engine, long seed) {
        return run(engine, seed, 2_000);
    }

    /** Builds an event log: "tick:id" for each run, plus cancel results. Same seed, same workload. */
    private static List<String> run(Supplier<TickTimer> engine, long seed, int maxDelay) {
        TickTimer timer = engine.get();
        SplittableRandom random = new SplittableRandom(seed);
        List<String> log = new ArrayList<>();
        List<Timeout> handles = new ArrayList<>();
        int[] ids = {0};

        class Step {
            void schedule(int depth) {
                int id = ids[0]++;
                long delay = pickDelay(random, maxDelay);
                handles.add(timer.schedule(() -> {
                    log.add(timer.now() + ":" + id);
                    if (depth < 2 && random.nextInt(4) == 0) {
                        schedule(depth + 1); // a task that schedules
                    }
                    if (random.nextInt(8) == 0 && !handles.isEmpty()) { // a task that cancels
                        log.add("in-task cancel " + handles.get(random.nextInt(handles.size())).cancel());
                    }
                }, delay));
            }
        }
        Step step = new Step();
        for (int round = 0; round < 3_000; round++) {
            int action = random.nextInt(100);
            if (action < 45) {
                step.schedule(0);
            } else if (action < 55 && !handles.isEmpty()) {
                log.add("cancel " + handles.get(random.nextInt(handles.size())).cancel());
            } else if (action < 58) {
                timer.advanceTo(timer.now() + random.nextInt(maxDelay)); // a jump
            } else {
                timer.tick();
            }
            if (round % 500 == 0) {
                log.add("pending " + timer.pending());
            }
        }
        timer.advanceTo(timer.now() + maxDelay + 1);
        log.add("pending " + timer.pending());
        return log;
    }

    /** Mostly small delays, with a bias towards powers of two and their neighbours. */
    private static long pickDelay(SplittableRandom random, int maxDelay) {
        if (random.nextInt(3) == 0) {
            long power = 1L << random.nextInt(1, 32 - Integer.numberOfLeadingZeros(maxDelay));
            long delay = power + random.nextInt(-1, 2);
            return Math.clamp(delay, 1, maxDelay);
        }
        return random.nextInt(1, maxDelay + 1);
    }
}
