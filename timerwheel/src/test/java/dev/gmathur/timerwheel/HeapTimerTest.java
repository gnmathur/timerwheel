package dev.gmathur.timerwheel;

import java.util.function.Consumer;

class HeapTimerTest implements UnboundedDelayContract {
    @Override
    public TickTimer newTimer(Consumer<? super Throwable> onError) {
        return TickTimer.heap(onError);
    }
}
