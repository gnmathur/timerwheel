package dev.gmathur.timerwheel;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.function.Consumer;

/**
 * A single timing wheel (Varghese and Lauck's scheme 4). A timer due at tick {@code d} lives in
 * bucket {@code d & mask}; each tick empties exactly one bucket. Schedule, cancel and tick are all
 * O(1), provided every delay is shorter than the wheel.
 */
final class SimpleWheelTimer implements TickTimer, WheelNode.Owner {

    private final Bucket[] buckets;
    private final int mask;
    private final Consumer<? super Throwable> onError;
    private long now;
    private int pending;

    SimpleWheelTimer(int wheelSize, Consumer<? super Throwable> onError) {
        Tasks.requirePowerOfTwo(wheelSize);
        this.onError = Objects.requireNonNull(onError, "onError");
        this.mask = wheelSize - 1;
        this.buckets = new Bucket[wheelSize];
        for (int i = 0; i < wheelSize; i++) {
            buckets[i] = new Bucket();
        }
    }

    @Override
    public Timeout schedule(Runnable task, long delayTicks) {
        Tasks.requireTask(task);
        // Design note: the cap is N - 1, not N. A task scheduling from inside tick() runs while the
        // current bucket is being emptied, and a delay of exactly N would land right back in it.
        if (delayTicks > mask) {
            throw new IllegalArgumentException(
                    "delayTicks must be between 1 and " + mask + ", got " + delayTicks);
        }
        var node = new WheelNode(this, Tasks.deadline(now, delayTicks), task);
        bucketFor(node.deadline).append(node);
        pending++;
        return node;
    }

    /** {@code tick & mask} is {@code tick mod N} for a power of two N: one AND instead of a division. */
    private Bucket bucketFor(long tick) {
        return buckets[(int) (tick & mask)];
    }

    @Override
    public void tick() {
        now++;
        Bucket bucket = bucketFor(now);
        // Take the head afresh each time: a task may cancel the next node in this same bucket.
        WheelNode node;
        while ((node = bucket.pollFirst()) != null) {
            assert node.deadline == now : "timer due at " + node.deadline + " found at " + now;
            pending--;
            node.expire(onError);
        }
    }

    @Override
    public void advanceTo(long tick) {
        if (pending == 0 && tick >= now) {
            now = tick; // nothing to fire on the way, so skip straight there
            return;
        }
        TickTimer.super.advanceTo(tick);
    }

    @Override
    public void cancelled(WheelNode node) {
        pending--;
    }

    @Override
    public long now() {
        return now;
    }

    @Override
    public int pending() {
        return pending;
    }

    @Override
    public List<Runnable> cancelAll() {
        List<Runnable> tasks = new ArrayList<>(pending);
        for (Bucket bucket : buckets) {
            bucket.cancelAllInto(tasks);
        }
        pending = 0;
        return tasks;
    }
}
