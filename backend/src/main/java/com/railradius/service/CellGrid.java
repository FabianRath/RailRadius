package com.railradius.service;

import com.railradius.util.Coordinates;

import java.util.Arrays;
import java.util.function.IntConsumer;
import java.util.function.IntPredicate;

/** Items by the 0.01° cell of the globe they lie in, to find those near a position (#110). */
final class CellGrid {

    private static final double CELL_DEG = 0.01;
    // Keeps the square finite at the poles
    private static final double MIN_COSINE = 0.01;
    // Offsets that make every cell row and column of the globe non-negative, so a cell key fits an int
    private static final int CELL_ROW_OFFSET = (int) Math.ceil(90 / CELL_DEG);
    private static final int CELL_COLUMNS = (int) Math.ceil(360 / CELL_DEG) + 1;
    private static final int CELL_COLUMN_OFFSET = (int) Math.ceil(180 / CELL_DEG);

    // The items of cell cellKeys[i] are items[cellStart[i] .. cellStart[i + 1])
    private final int[] cellKeys;
    private final int[] cellStart;
    private final int[] items;

    /** @param entries from {@link #entry}; sorted in place */
    CellGrid(long[] entries) {
        Arrays.sort(entries);
        items = new int[entries.length];
        int[] keys = new int[entries.length];
        int[] starts = new int[entries.length + 1];
        int cells = 0;
        for (int i = 0; i < entries.length; i++) {
            int key = (int) (entries[i] >>> Integer.SIZE);
            if (cells == 0 || keys[cells - 1] != key) {
                keys[cells] = key;
                starts[cells++] = i;
            }
            items[i] = (int) entries[i];
        }
        starts[cells] = entries.length;
        cellKeys = Arrays.copyOf(keys, cells);
        cellStart = Arrays.copyOf(starts, cells + 1);
    }

    /** The item in the cell of the position. */
    static long entry(double lat, double lon, int item) {
        return (long) (cellRow(lat) * CELL_COLUMNS + cellColumn(lon)) << Integer.SIZE | item;
    }

    /** Every item in a cell that the square around the position touches, so also some farther away. */
    void forEachNear(double lat, double lon, double radiusMeters, IntConsumer action) {
        anyNear(lat, lon, radiusMeters, item -> {
            action.accept(item);
            return false;
        });
    }

    /** Whether the test holds for one of the items that {@link #forEachNear} hands over; stops at the first. */
    boolean anyNear(double lat, double lon, double radiusMeters, IntPredicate test) {
        double latRadiusDeg = radiusMeters / Coordinates.METERS_PER_DEGREE_LATITUDE;
        double lonRadiusDeg = latRadiusDeg / Math.max(Math.cos(Math.toRadians(lat)), MIN_COSINE);
        int firstRow = cellRow(lat - latRadiusDeg), lastRow = cellRow(lat + latRadiusDeg);
        int firstColumn = cellColumn(lon - lonRadiusDeg), lastColumn = cellColumn(lon + lonRadiusDeg);
        for (int row = firstRow; row <= lastRow; row++) {
            for (int column = firstColumn; column <= lastColumn; column++) {
                int cell = Arrays.binarySearch(cellKeys, row * CELL_COLUMNS + column);
                if (cell < 0) continue;
                for (int i = cellStart[cell]; i < cellStart[cell + 1]; i++) {
                    if (test.test(items[i])) return true;
                }
            }
        }
        return false;
    }

    private static int cellRow(double lat) {
        return (int) Math.floor(lat / CELL_DEG) + CELL_ROW_OFFSET;
    }

    private static int cellColumn(double lon) {
        return (int) Math.floor(lon / CELL_DEG) + CELL_COLUMN_OFFSET;
    }
}
