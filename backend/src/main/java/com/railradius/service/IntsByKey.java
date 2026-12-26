package com.railradius.service;

import java.util.Arrays;
import java.util.stream.IntStream;

/**
 * Ints under long keys, those of a key in the order they were added; without an object per key. The lookup is an
 * open-addressing table with linear probing: a slot holds its first entry + 1, 0 is empty.
 */
final class IntsByKey {

    private static final int INITIAL_CAPACITY = 1024;
    private static final int NONE = -1;

    private int size;
    private long[] keys = new long[INITIAL_CAPACITY];
    private int[] values = new int[INITIAL_CAPACITY];
    // By entry the key's next one, and by a key's first entry its last one
    private int[] next = new int[INITIAL_CAPACITY];
    private int[] last = new int[INITIAL_CAPACITY];
    // Twice as many as entries, so at most half full
    private int[] slots = new int[2 * INITIAL_CAPACITY];

    void add(long key, int value) {
        if (size == keys.length) grow();
        keys[size] = key;
        values[size] = value;
        next[size] = NONE;
        link(size++);
    }

    private void link(int entry) {
        int slot = slotOf(keys[entry]);
        if (slots[slot] == 0) {
            slots[slot] = entry + 1;
        } else {
            next[last[slots[slot] - 1]] = entry;
        }
        last[slots[slot] - 1] = entry;
    }

    private void grow() {
        int capacity = 2 * size;
        keys = Arrays.copyOf(keys, capacity);
        values = Arrays.copyOf(values, capacity);
        next = Arrays.copyOf(next, capacity);
        last = Arrays.copyOf(last, capacity);
        slots = new int[2 * capacity];
        Arrays.fill(next, 0, size, NONE);
        for (int entry = 0; entry < size; entry++) link(entry);
    }

    /** The slot with the key, or the empty one where it belongs. */
    private int slotOf(long key) {
        int slot = LongHash.of(key) & (slots.length - 1);
        while (slots[slot] != 0 && keys[slots[slot] - 1] != key) slot = (slot + 1) & (slots.length - 1);
        return slot;
    }

    boolean contains(long key) {
        return slots[slotOf(key)] != 0;
    }

    /** The key's ints; none if it has none. */
    int[] get(long key) {
        return IntStream.iterate(slots[slotOf(key)] - 1, entry -> entry != NONE, entry -> next[entry])
                .map(entry -> values[entry]).toArray();
    }

    /** Each key once. */
    long[] keys() {
        return Arrays.stream(slots).filter(slot -> slot != 0).mapToLong(slot -> keys[slot - 1]).toArray();
    }
}
