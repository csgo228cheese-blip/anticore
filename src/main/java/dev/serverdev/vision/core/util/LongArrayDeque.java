package dev.serverdev.vision.core.util;

import java.util.NoSuchElementException;

/** Growable FIFO long queue backed by a circular array. Not thread-safe. */
public final class LongArrayDeque {
    private long[] values;
    private int head;
    private int tail;
    private int size;

    public LongArrayDeque() {
        this(16);
    }

    public LongArrayDeque(int expected) {
        int cap = 16;
        while (cap < expected) {
            cap <<= 1;
        }
        values = new long[cap];
    }

    public int size() {
        return size;
    }

    public boolean isEmpty() {
        return size == 0;
    }

    public void addLast(long value) {
        if (size == values.length) {
            grow();
        }
        values[tail] = value;
        tail = (tail + 1) & (values.length - 1);
        size++;
    }

    public long pollFirst() {
        if (size == 0) {
            throw new NoSuchElementException("queue is empty");
        }
        long value = values[head];
        head = (head + 1) & (values.length - 1);
        size--;
        return value;
    }

    public void clear() {
        head = 0;
        tail = 0;
        size = 0;
    }

    private void grow() {
        long[] old = values;
        long[] next = new long[old.length << 1];
        for (int i = 0; i < size; i++) {
            next[i] = old[(head + i) & (old.length - 1)];
        }
        values = next;
        head = 0;
        tail = size;
    }
}