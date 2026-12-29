package com.railradius.service;

import java.util.function.IntPredicate;
import java.util.function.IntToLongFunction;
import java.util.stream.IntStream;
import java.util.stream.LongStream;

/**
 * A {@link CellGrid} over points that are numbered along lines, as those of a {@link TrackNetwork}: consecutive points
 * mostly lie in one cell, so the grid holds one item per run of them instead of one per point.
 */
final class RunGrid {

    // Run r holds the points runStart[r] .. runStart[r + 1] - 1
    private final int[] runStart;
    private final CellGrid runs;

    /** @param cellEntry {@link CellGrid#entry} of a point, with item 0 */
    RunGrid(int pointCount, IntToLongFunction cellEntry) {
        IntStream.Builder starts = IntStream.builder();
        LongStream.Builder entries = LongStream.builder();
        long cell = -1;
        int run = 0;
        for (int p = 0; p < pointCount; p++) {
            long entry = cellEntry.applyAsLong(p);
            if (entry == cell) continue;
            cell = entry;
            starts.add(p);
            entries.add(entry | run++);
        }
        starts.add(pointCount);
        runStart = starts.build().toArray();
        runs = new CellGrid(entries.build().toArray());
    }

    /**
     * Whether the test holds for one of the points in a cell that the square around the position touches: cell by
     * cell, a cell's points in ascending order; stops at the first.
     */
    boolean anyNear(double lat, double lon, double radiusMeters, IntPredicate test) {
        return runs.anyNear(lat, lon, radiusMeters, run -> {
            for (int p = runStart[run]; p < runStart[run + 1]; p++) {
                if (test.test(p)) return true;
            }
            return false;
        });
    }
}
