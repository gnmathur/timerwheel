package dev.gmathur.timerwheel;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.function.Consumer;

/**
 * A hierarchical timing wheel (Varghese and Lauck's scheme 7): a stack of wheels, like the second,
 * minute and hour hands of a clock.
 *
 * <p>With wheels of {@code N = 2^b} buckets, a bucket on level {@code L} covers {@code N^L} ticks, so
 * each level spans N times more time than the one below. Levels are allocated lazily, and there are
 * enough of them ({@code ceil(64 / b)}) to cover every possible {@code long} deadline.
 *
 * <h2>Placement rule</h2>
 * A timer due at tick {@code d} goes on the lowest level {@code L} at which {@code d} and {@code now}
 * share the same level-{@code L+1} unit, that is {@code d >>> b(L+1) == now >>> b(L+1)}, in bucket
 * {@code (d >>> bL) & mask}. Design note: this is deliberately <em>not</em> "the lowest level whose
 * span covers the delay". Placing by aligned units means every timer with the same deadline always
 * sits in the same bucket, whenever it was scheduled, which is what keeps equal deadlines firing in
 * scheduling order across cascades.
 *
 * <h2>Cascading</h2>
 * When {@code now} crosses into a new level-{@code L} unit (its low {@code bL} bits are all zero),
 * that unit's level-{@code L} bucket is emptied and its timers re-placed, which moves them to a lower
 * level. Higher levels cascade first, all before level 0 fires, so a timer due exactly on a unit
 * boundary still fires on time. Each timer moves at most once per level, so a timer's total cost is
 * O(levels it passes through), and schedule, cancel and a typical tick are O(1).
 */
final class HierarchicalWheelTimer implements TickTimer, WheelNode.Owner {

    private final int bits;
    private final int mask;
    private final int levels;
    private final Bucket[][] wheels;
    private final Consumer<? super Throwable> onError;
    private long now;
    private int pending;

    HierarchicalWheelTimer(int wheelSize, Consumer<? super Throwable> onError) {
        Tasks.requirePowerOfTwo(wheelSize);
        this.onError = Objects.requireNonNull(onError, "onError");
        this.bits = Integer.numberOfTrailingZeros(wheelSize);
        this.mask = wheelSize - 1;
        this.levels = Math.ceilDiv(Long.SIZE, bits);
        this.wheels = new Bucket[levels][];
        this.wheels[0] = newWheel(wheelSize);
    }

    private static Bucket[] newWheel(int size) {
        var wheel = new Bucket[size];
        for (int i = 0; i < size; i++) {
            wheel[i] = new Bucket();
        }
        return wheel;
    }

    @Override
    public Timeout schedule(Runnable task, long delayTicks) {
        Tasks.requireTask(task);
        var node = new WheelNode(this, Tasks.deadline(now, delayTicks), task);
        place(node);
        pending++;
        return node;
    }

    /** Puts a node in its bucket according to the placement rule in the class comment. */
    private void place(WheelNode node) {
        int level = levelFor(node.deadline);
        Bucket[] wheel = wheels[level];
        if (wheel == null) {
            wheel = wheels[level] = newWheel(mask + 1);
        }
        wheel[(int) ((node.deadline >>> (bits * level)) & mask)].append(node);
    }

    private int levelFor(long deadline) {
        for (int level = 0; ; level++) {
            int shift = bits * (level + 1);
            if (shift >= Long.SIZE || (deadline >>> shift) == (now >>> shift)) {
                return level;
            }
        }
    }

    @Override
    public void tick() {
        now++;
        // now has k trailing zero bits, so it has just entered a new unit on every level up to k / b.
        int top = Math.min(levels - 1, Long.numberOfTrailingZeros(now) / bits);
        for (int level = top; level >= 1; level--) {
            cascade(level);
        }
        Bucket bucket = wheels[0][(int) (now & mask)];
        // Pop afresh each time: a task may cancel the next node. Tasks can't add to this bucket, since a
        // new deadline d > now in the same level-1 unit always maps to a different level-0 bucket.
        WheelNode node;
        while ((node = bucket.pollFirst()) != null) {
            assert node.deadline == now : "timer due at " + node.deadline + " found at " + now;
            pending--;
            node.expire(onError);
        }
    }

    private void cascade(int level) {
        Bucket[] wheel = wheels[level];
        if (wheel == null) {
            return;
        }
        Bucket bucket = wheel[(int) ((now >>> (bits * level)) & mask)];
        WheelNode node;
        while ((node = bucket.pollFirst()) != null) {
            assert levelFor(node.deadline) < level : "cascade must move timers down";
            place(node);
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
        for (Bucket[] wheel : wheels) {
            if (wheel != null) {
                for (Bucket bucket : wheel) {
                    bucket.cancelAllInto(tasks);
                }
            }
        }
        pending = 0;
        return tasks;
    }
}
