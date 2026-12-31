package com.railradius.service;

/**
 * Packs points of a {@link PlaceGrid} as a set: the box is halved again and again, and how many are in each half is
 * told ({@code codePlaces} of {@code frontend/js/station-table.js} reads them). So they come out in the order of the
 * halves, not the one they went in.
 */
final class PlaceSet {

    private static final int SPLIT = 2;

    private final NumberCoder coder;
    private final int[] rows;
    private final int[] columns;
    private final int tier;
    // Positions in rows and columns, in the order of the halves
    private final int[] order;
    private final int[] aside;

    private PlaceSet(NumberCoder coder, int[] rows, int[] columns, int tier) {
        this.coder = coder;
        this.rows = rows;
        this.columns = columns;
        this.tier = tier;
        this.order = new int[rows.length];
        this.aside = new int[rows.length];
        for (int i = 0; i < order.length; i++) order[i] = i;
    }

    /**
     * Packs the points (rows[i], columns[i]) of the grid, and returns their positions in the order they are unpacked
     * in; points of the same halves keep the order they went in.
     *
     * @param tier what the points are of, which predicts how they lie
     */
    static int[] pack(NumberCoder coder, PlaceGrid grid, int[] rows, int[] columns, int tier) {
        PlaceSet set = new PlaceSet(coder, rows, columns, tier);
        set.halve(0, rows.length, 0, 0, grid.rows(), grid.columns(), 0);
        return set.order;
    }

    private void halve(int from, int to, int row, int column, int high, int wide, int before) {
        int count = to - from;
        if (count == 0 || (high == 1 && wide == 1)) return;
        boolean across = high >= wide;
        int half = (across ? high : wide) / 2;
        int middle = (across ? row : column) + half;
        int end = partition(from, to, across ? rows : columns, middle);
        int near = end - from;
        if (count == 1) coder.even(1 - near, 2); else split(near, count, log2(Math.max(high, wide)), before);
        int next = (before * 3 + (near == 0 || near == count ? 1 : 2)) % 27;
        halve(from, end, row, column, across ? half : high, across ? wide : half, next);
        halve(end, to, across ? middle : row, across ? column : middle, across ? high - half : high,
                across ? wide : wide - half, next);
    }

    /** Puts the points below the middle first, each side in the order it had, and returns where the others begin. */
    private int partition(int from, int to, int[] places, int middle) {
        int end = from;
        int others = 0;
        for (int i = from; i < to; i++) {
            if (places[order[i]] < middle) order[end++] = order[i];
            else aside[others++] = order[i];
        }
        System.arraycopy(aside, 0, order, end, others);
        return end;
    }

    private void split(int near, int count, int size, int before) {
        int few = count < 16 ? count : 16 + log2(count);
        int[] contexts = {NumberCoder.hash(few, 0), NumberCoder.hash(few, before),
            NumberCoder.hash(few, NumberCoder.hash(size, 1)), NumberCoder.hash(few, NumberCoder.hash(size, before)),
            NumberCoder.hash(few, NumberCoder.hash(before % 3, tier))};
        boolean oneHalf = near == 0 || near == count;
        coder.decide(SPLIT, 1, oneHalf, 0, contexts);
        if (oneHalf) {
            coder.bit(near == 0, 0.5);
            return;
        }
        // Digit by digit, as each half's share of the count
        int low = 1;
        int high = count;
        int node = 1;
        while (high - low > 1) {
            int middle = low + high >> 1;
            boolean below = near < middle;
            if (node < 32) coder.decide(SPLIT, node + 1, below, 0, contexts); else coder.bit(below, 0.5);
            node = node * 2 + (below ? 1 : 0);
            if (below) high = middle; else low = middle;
        }
    }

    static int log2(int number) {
        return 31 - Integer.numberOfLeadingZeros(number);
    }
}
