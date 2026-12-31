package com.railradius.service;

import java.util.Arrays;
import java.util.Objects;

/** A growable list of ints without boxing. */
final class IntList {

    private static final int INITIAL_CAPACITY = 16;

    private int[] values = new int[INITIAL_CAPACITY];
    private int size;

    void add(int value) {
        if (size == values.length) values = Arrays.copyOf(values, size * 2);
        values[size++] = value;
    }

    void set(int index, int value) {
        Objects.checkIndex(index, size);
        values[index] = value;
    }

    int get(int index) {
        return values[index];
    }

    int size() {
        return size;
    }

    int[] toArray() {
        return Arrays.copyOf(values, size);
    }
}
