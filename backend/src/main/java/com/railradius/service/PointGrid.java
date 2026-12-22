package com.railradius.service;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.ToDoubleFunction;

/** Points (stations, places) bucketed into square cells of {@code cellSizeDeg}, so only nearby ones are compared. */
final class PointGrid<T> {

    private final double cellSizeDeg;
    private final Map<Long, List<T>> byCell = new HashMap<>();

    PointGrid(Collection<T> points, double cellSizeDeg, ToDoubleFunction<T> latitude, ToDoubleFunction<T> longitude) {
        this.cellSizeDeg = cellSizeDeg;
        for (T point : points) {
            long key = cellKey(cell(latitude.applyAsDouble(point)), cell(longitude.applyAsDouble(point)));
            byCell.computeIfAbsent(key, k -> new ArrayList<>()).add(point);
        }
    }

    /** The points in the 3×3 block of cells around the position's own cell. */
    List<T> near(double latitude, double longitude) {
        List<T> result = new ArrayList<>();
        int cellX = cell(latitude);
        int cellY = cell(longitude);
        for (int dx = -1; dx <= 1; dx++) {
            for (int dy = -1; dy <= 1; dy++) {
                result.addAll(byCell.getOrDefault(cellKey(cellX + dx, cellY + dy), List.of()));
            }
        }
        return result;
    }

    private int cell(double degrees) {
        return (int) Math.floor(degrees / cellSizeDeg);
    }

    private static long cellKey(int cellX, int cellY) {
        return ((long) cellX << Integer.SIZE) | (cellY & 0xFFFFFFFFL);
    }
}
