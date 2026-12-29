package com.railradius.service;

import java.util.function.IntPredicate;
import java.util.function.IntToLongFunction;
import java.util.stream.LongStream;

/**
 * A {@link CellGrid} over points that are numbered along lines, as those of a {@link TrackNetwork}: consecutive points
 * mostly lie in one cell, so the grid holds one item per run of them, its first point, instead of one per point.
 */
final class RunGrid {

    private final int pointCount;
    private final IntToLongFunction cellEntry;
    private final CellGrid runs;

    /** @param cellEntry {@link CellGrid#entry} of a point, with item 0; kept to find where a run ends */
    RunGrid(int pointCount, IntToLongFunction cellEntry) {
        this.pointCount = pointCount;
        this.cellEntry = cellEntry;
        LongStream.Builder entries = LongStream.builder();
        long cell = -1;
        for (int p = 0; p < pointCount; p++) {
            long entry = cellEntry.applyAsLong(p);
            if (entry == cell) continue;
            cell = entry;
            entries.add(entry | p);
        }
        runs = new CellGrid(entries.build().toArray());
    }

    /**
     * Whether the test holds for one of the points in a cell that the square around the position touches: cell by
     * cell, a cell's points in ascending order; stops at the first.
     */
    boolean anyNear(double lat, double lon, double radiusMeters, IntPredicate test) {
        return runs.anyNear(lat, lon, radiusMeters, first -> {
            long cell = cellEntry.applyAsLong(first);
            int p = first;
            do {
                if (test.test(p)) return true;
            } while (++p < pointCount && cellEntry.applyAsLong(p) == cell);
            return false;
        });
    }
}
