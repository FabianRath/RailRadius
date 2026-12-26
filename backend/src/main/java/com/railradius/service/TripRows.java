package com.railradius.service;

import java.util.Arrays;

/** The rows of one trip in {@link RailStopTimes}: one range of them, or several where the file scatters the trip. */
final class TripRows {

    // Each range's first row and end
    private int[] bounds = {};

    void add(int firstRow, int endRow) {
        bounds = Arrays.copyOf(bounds, bounds.length + 2);
        bounds[bounds.length - 2] = firstRow;
        bounds[bounds.length - 1] = endRow;
    }

    int rangeCount() {
        return bounds.length / 2;
    }

    int firstRow(int range) {
        return bounds[2 * range];
    }

    int endRow(int range) {
        return bounds[2 * range + 1];
    }
}
