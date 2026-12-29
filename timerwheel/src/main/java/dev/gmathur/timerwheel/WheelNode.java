package dev.gmathur.timerwheel;

/**
 * One scheduled task in a wheel engine.
 *
 * <p>Design note: the node is three things at once. It is the task's record (deadline, task, state),
 * a link in its bucket's circular doubly linked list, and the {@link Timeout} handle given to the
 * caller. Because the handle <em>is</em> the list node, cancelling needs no search: the node unlinks
 * itself in O(1). Keeping the links inside the element (an "intrusive" list) also means one
 * allocation per timer instead of two, which matters when millions are scheduled and cancelled.
 *
 * <p>Not thread-safe: owned by a single-threaded engine.
 */
final class WheelNode implements Timeout {

    enum State { PENDING, EXPIRED, CANCELLED }

    /** Told when a node cancels itself, so the engine can keep its pending count exact. */
    interface Owner {
        void cancelled(WheelNode node);
    }

    final long deadline;
    final Runnable task;
    private final Owner owner;

    /** Laps still to wait. Used only by the hashed wheel; 8 bytes is cheaper than a second node class. */
    long rounds;

    WheelNode prev = this;
    WheelNode next = this;
    State state = State.PENDING;

    WheelNode(Owner owner, long deadline, Runnable task) {
        this.owner = owner;
        this.deadline = deadline;
        this.task = task;
    }

    /** A list head: never scheduled, never runs. */
    static WheelNode sentinel() {
        return new WheelNode(null, Long.MIN_VALUE, null);
    }

    /** Adds this node just before {@code sentinel}, which in a circular list is the tail. */
    void linkBefore(WheelNode sentinel) {
        prev = sentinel.prev;
        next = sentinel;
        sentinel.prev.next = this;
        sentinel.prev = this;
    }

    /**
     * Removes this node from whatever list it is in, in O(1). Afterwards it points at itself, which
     * makes a second unlink harmless and stops a dead node from keeping its old neighbours reachable.
     */
    void unlink() {
        prev.next = next;
        next.prev = prev;
        prev = this;
        next = this;
    }

    /** Marks the node expired and runs its task. */
    void expire(java.util.function.Consumer<? super Throwable> onError) {
        state = State.EXPIRED;
        Tasks.runSafely(task, onError);
    }

    @Override
    public boolean cancel() {
        if (state != State.PENDING) {
            return false;
        }
        state = State.CANCELLED;
        unlink();
        owner.cancelled(this);
        return true;
    }

    @Override
    public boolean isCancelled() {
        return state == State.CANCELLED;
    }

    @Override
    public boolean isExpired() {
        return state == State.EXPIRED;
    }

    @Override
    public String toString() {
        return "WheelNode[deadline=" + deadline + ", state=" + state + "]";
    }
}
