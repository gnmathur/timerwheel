package dev.gmathur.timerwheel;

import java.util.List;

/**
 * A circular, doubly linked list of {@link WheelNode}s headed by a sentinel.
 *
 * <p>Design note: the sentinel removes every special case. An empty bucket is a sentinel that points
 * at itself, so append and unlink never test for null or for the ends of the list.
 */
final class Bucket {

    private final WheelNode sentinel = WheelNode.sentinel();

    boolean isEmpty() {
        return sentinel.next == sentinel;
    }

    /** Appends at the tail, which keeps each bucket in scheduling (FIFO) order. */
    void append(WheelNode node) {
        node.linkBefore(sentinel);
    }

    /** Removes and returns the head, or {@code null} if the bucket is empty. */
    WheelNode pollFirst() {
        WheelNode first = sentinel.next;
        if (first == sentinel) {
            return null;
        }
        first.unlink();
        return first;
    }

    /** Moves every node to the tail of {@code target} in O(1), by splicing the two lists. */
    void moveAllTo(Bucket target) {
        if (isEmpty()) {
            return;
        }
        WheelNode first = sentinel.next;
        WheelNode last = sentinel.prev;
        WheelNode tail = target.sentinel.prev;
        tail.next = first;
        first.prev = tail;
        last.next = target.sentinel;
        target.sentinel.prev = last;
        sentinel.next = sentinel;
        sentinel.prev = sentinel;
    }

    /** Cancels every node, adding its task to {@code into}. Used by {@code cancelAll()}. */
    void cancelAllInto(List<Runnable> into) {
        WheelNode node;
        while ((node = pollFirst()) != null) {
            node.state = WheelNode.State.CANCELLED;
            into.add(node.task);
        }
    }
}
