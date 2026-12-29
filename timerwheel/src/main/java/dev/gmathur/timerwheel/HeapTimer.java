package dev.gmathur.timerwheel;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;
import java.util.PriorityQueue;
import java.util.function.Consumer;

/**
 * The baseline engine: a binary heap ordered by deadline. Scheduling costs O(log n), cancelling only
 * sets a flag, and each expiry costs O(log n).
 *
 * <p>It is simple enough to be obviously correct, which makes it the reference that every wheel is
 * checked against in the differential tests.
 */
final class HeapTimer implements TickTimer {

    /**
     * One scheduled task: both the heap entry and the caller's handle. An inner (non-static) class,
     * so that cancelling can keep the timer's live count exact without searching the heap.
     */
    private final class Entry implements Timeout {
        private final long deadline;
        private final long sequence;
        private final Runnable task;
        private boolean cancelled;
        private boolean expired;

        Entry(long deadline, long sequence, Runnable task) {
            this.deadline = deadline;
            this.sequence = sequence;
            this.task = task;
        }

        @Override
        public boolean cancel() {
            if (cancelled || expired) {
                return false;
            }
            // Design note: lazy cancellation. Removing from the middle of a PriorityQueue is O(n), so
            // the entry stays in the heap and tick() discards it when it reaches the top.
            cancelled = true;
            live--;
            return true;
        }

        @Override
        public boolean isCancelled() {
            return cancelled;
        }

        @Override
        public boolean isExpired() {
            return expired;
        }
    }

    /** Deadline first; the sequence number makes equal deadlines fire in scheduling order. */
    private static final Comparator<Entry> BY_DEADLINE_THEN_SEQUENCE =
            Comparator.<Entry>comparingLong(entry -> entry.deadline)
                      .thenComparingLong(entry -> entry.sequence);

    private final PriorityQueue<Entry> queue = new PriorityQueue<>(BY_DEADLINE_THEN_SEQUENCE);
    private final Consumer<? super Throwable> onError;
    private long now;
    private long nextSequence;
    private int live;

    HeapTimer(Consumer<? super Throwable> onError) {
        this.onError = Objects.requireNonNull(onError, "onError");
    }

    @Override
    public Timeout schedule(Runnable task, long delayTicks) {
        Tasks.requireTask(task);
        var entry = new Entry(Tasks.deadline(now, delayTicks), nextSequence++, task);
        queue.add(entry);
        live++;
        return entry;
    }

    @Override
    public void tick() {
        now++;
        while (!queue.isEmpty() && queue.peek().deadline <= now) {
            var entry = queue.poll();
            if (entry.cancelled) {
                continue;
            }
            entry.expired = true;
            live--;
            Tasks.runSafely(entry.task, onError);
        }
    }

    @Override
    public void advanceTo(long tick) {
        if (live == 0 && tick >= now) {
            queue.clear(); // only lazily cancelled entries can be left
            now = tick;
            return;
        }
        TickTimer.super.advanceTo(tick);
    }

    @Override
    public long now() {
        return now;
    }

    @Override
    public int pending() {
        return live;
    }

    @Override
    public List<Runnable> cancelAll() {
        List<Runnable> tasks = new ArrayList<>(live);
        for (Entry entry : queue) {
            if (!entry.cancelled && !entry.expired) {
                entry.cancelled = true;
                tasks.add(entry.task);
            }
        }
        queue.clear();
        live = 0;
        return tasks;
    }
}
