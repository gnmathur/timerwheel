package dev.gmathur.timerwheel.benchmarks;

import dev.gmathur.timerwheel.TickTimer;
import java.util.function.Supplier;

/** The engines under test, by the name JMH shows in its report. */
public enum Engines {
    HEAP(TickTimer::heap),
    HASHED_WHEEL(() -> TickTimer.hashedWheel(512)),
    HIERARCHICAL_WHEEL(() -> TickTimer.hierarchicalWheel(64));

    private final Supplier<TickTimer> factory;

    Engines(Supplier<TickTimer> factory) {
        this.factory = factory;
    }

    TickTimer create() {
        return factory.get();
    }
}
