package dev.gmathur.timerwheel;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.function.Consumer;

/**
 * A hashed timing wheel (Varghese and Lauck's scheme 6), in the style of Netty's
 * {@code HashedWheelTimer}.
 *
 * <p>The wheel stays small, and any delay is accepted. A timer due at tick {@code d} still lives in
 * bucket {@code d & mask}, but it also records how many more full laps of the wheel it must wait
 * ({@link WheelNode#rounds}). Each time the cursor passes its bucket, a timer with rounds left loses
 * one; a timer with none left fires.
 *
 * <p>Trade-off: schedule and cancel stay O(1), but a tick touches every timer in its bucket,
 * including those that are not due yet. That cost is roughly {@code n / N} per tick, so pick a wheel
 * large enough that most buckets hold few far-future timers. The hierarchical wheel avoids it.
 */
final class HashedWheelTimer implements TickTimer, WheelNode.Owner {

    private final Bucket[] buckets;
    private final int mask;
    private final int bits;
    private final Consumer<? super Throwable> onError;

    /** Scratch lists reused by tick(), so a tick allocates nothing. */
    private final Bucket visiting = new Bucket();
    private final Bucket due = new Bucket();

    private long now;
    private int pending;

    HashedWheelTimer(int wheelSize, Consumer<? super Throwable> onError) {
        Tasks.requirePowerOfTwo(wheelSize);
        this.onError = Objects.requireNonNull(onError, "onError");
        this.mask = wheelSize - 1;
        this.bits = Integer.numberOfTrailingZeros(wheelSize);
        this.buckets = new Bucket[wheelSize];
        for (int i = 0; i < wheelSize; i++) {
            buckets[i] = new Bucket();
        }
    }

    @Override
    public Timeout schedule(Runnable task, long delayTicks) {
        Tasks.requireTask(task);
        var node = new WheelNode(this, Tasks.deadline(now, delayTicks), task);
        // The cursor visits the node's bucket every N ticks. Before the deadline it passes it
        // (delay - 1) / N times, and each of those visits must leave the node alone.
        node.rounds = (delayTicks - 1) >>> bits;
        buckets[(int) (node.deadline & mask)].append(node);
        pending++;
        return node;
    }

    @Override
    public void tick() {
        now++;
        Bucket bucket = buckets[(int) (now & mask)];
        if (bucket.isEmpty()) {
            return;
        }
        // Design note: two passes, so callbacks can never disturb the walk.
        // Pass 1 splices the bucket out in O(1), puts the not-yet-due nodes back with one round fewer,
        // and collects the due ones. No user code runs during this pass.
        bucket.moveAllTo(visiting);
        WheelNode node;
        while ((node = visiting.pollFirst()) != null) {
            if (node.rounds == 0) {
                assert node.deadline == now : "timer due at " + node.deadline + " found at " + now;
                due.append(node);
            } else {
                node.rounds--;
                bucket.append(node);
            }
        }
        // Pass 2 runs the due tasks. Anything they schedule lands behind the nodes already put back,
        // which keeps equal deadlines in scheduling order. A task may also cancel a node still in
        // `due`; that node unlinks itself and simply never runs.
        while ((node = due.pollFirst()) != null) {
            pending--;
            node.expire(onError);
        }
    }

    @Override
    public void advanceTo(long tick) {
        if (pending == 0 && tick >= now) {
            now = tick;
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
        due.cancelAllInto(tasks); // not empty if a task calls this: the rest of the current tick's tasks
        for (Bucket bucket : buckets) {
            bucket.cancelAllInto(tasks);
        }
        pending = 0;
        return tasks;
    }
}
