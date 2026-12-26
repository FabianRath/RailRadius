package com.railradius.service;

import java.util.Arrays;

/**
 * The distinct edges trips run between two stations without a stop between, numbered in the order they were first
 * added. The lookup is an open-addressing table with linear probing: a slot holds number + 1, 0 is empty.
 */
final class StationEdges {

    static final int UNKNOWN = -1;

    private static final int INITIAL_CAPACITY = 64;

    // The from station in the high half, the to station in the low half
    private long[] edges = new long[INITIAL_CAPACITY];
    // Twice as many as edges, so at most half full
    private int[] slots = new int[2 * INITIAL_CAPACITY];
    private int size;

    /** Adds the edge if it is new; returns its number. */
    int add(int from, int to) {
        long edge = edge(from, to);
        int slot = slotOf(edge);
        if (slots[slot] != 0) return slots[slot] - 1;
        if (size == edges.length) {
            grow();
            slot = slotOf(edge);
        }
        edges[size] = edge;
        slots[slot] = ++size;
        return size - 1;
    }

    /** {@link #UNKNOWN} if there is no such edge. */
    int numberOf(int from, int to) {
        return slots[slotOf(edge(from, to))] - 1;
    }

    int size() {
        return size;
    }

    int from(int number) {
        return (int) (edges[number] >>> Integer.SIZE);
    }

    int to(int number) {
        return (int) edges[number];
    }

    private static long edge(int from, int to) {
        return (long) from << Integer.SIZE | to;
    }

    /** The slot with the edge, or the empty one where it belongs. */
    private int slotOf(long edge) {
        int slot = LongHash.of(edge) & (slots.length - 1);
        while (slots[slot] != 0 && edges[slots[slot] - 1] != edge) slot = (slot + 1) & (slots.length - 1);
        return slot;
    }

    private void grow() {
        edges = Arrays.copyOf(edges, 2 * edges.length);
        slots = new int[2 * edges.length];
        for (int number = 0; number < size; number++) slots[slotOf(edges[number])] = number + 1;
    }
}
