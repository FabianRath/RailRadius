package com.railradius.service;

import com.railradius.dto.AdminLandscape.StationPeak;
import com.railradius.dto.AdminLandscape.TrackStretch;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.BiConsumer;

/**
 * The landscape's height field (#349, #464): stations as peaks, tracks as ridges, on a Web Mercator grid. Does what
 * {@code heightField}, {@code flattenWater}, {@code withAloneKm} and {@code thinned} of
 * {@code frontend/js/landscape-field.js} do, with its rounding: weights and heights are floats, computed in double.
 * {@code LandscapeFieldTest} holds the two together.
 */
final class LandscapeField {

    static final int MAX_CELLS = 4096;
    private static final double MIN_CELL_KM = 0.5;
    private static final double EARTH_KM = 40075;
    private static final double KM_PER_DEGREE = EARTH_KM / 360;
    private static final double PEAK_SIGMA_KM = 9;
    private static final double RIDGE_SIGMA_KM = 6;
    private static final double KERNEL_SIGMAS = 3;
    private static final double RIDGE_SHARE = 0.75;
    private static final double RIDGE_STEP_CELLS = 2;
    // Heights are joined as (a^8 + b^8)^(1/8), a smooth maximum
    private static final double JOIN_POWER = 8;
    private static final double COAST_KM = 2;
    // No busier station within the searched rings
    private static final double FAR_KM = 999;
    private static final int MAX_RINGS = 8;
    // A degree of longitude is over 34 km up to 72° N, the landscape's northern end
    private static final double MIN_KM_PER_CELL_DEGREE = 34;

    private LandscapeField() {
    }

    /**
     * Square cells in Mercator units; sample (column, row) lies at (left + column * cell, top + row * cell).
     */
    record Grid(double left, double top, double cell, int width, int height, double cellKm) {

        double column(double longitude) {
            return (mercatorX(longitude) - left) / cell;
        }

        double row(double latitude) {
            return (mercatorY(latitude) - top) / cell;
        }

        /** The grid with its width and height raised to multiples of factor. */
        Grid roundedUp(int factor) {
            return new Grid(left, top, cell, Math.ceilDiv(width, factor) * factor,
                    Math.ceilDiv(height, factor) * factor, cellKm);
        }
    }

    record NamedPeak(StationPeak station, double aloneKm) {}

    /** Weights around a point, over a square of side 2 * radius + 1. */
    private record Kernel(int radius, float[] weights) {}

    private interface Cells {
        void visit(int index, double value);
    }

    static double mercatorX(double longitude) {
        return (longitude + 180) / 360;
    }

    static double mercatorY(double latitude) {
        return 0.5 - Math.log(Math.tan(Math.PI / 4 + latitude * Math.PI / 360)) / (2 * Math.PI);
    }

    private static double latitudeOf(double y) {
        return Math.atan(Math.sinh(Math.PI * (1 - 2 * y))) * 180 / Math.PI;
    }

    /** The Mercator box around the stations and tracks, with room for the mountains at its edges. */
    static Grid gridAround(List<StationPeak> stations, List<TrackStretch> stretches, int maxCells) {
        double[] box = {1, 0, 1, 0};
        stations.forEach(station -> include(box, station.getLongitude(), station.getLatitude()));
        for (TrackStretch stretch : stretches) {
            for (float[] point : stretch.getPoints()) include(box, point[0], point[1]);
        }
        double kmPerUnit = EARTH_KM * Math.cos(latitudeOf((box[2] + box[3]) / 2) * Math.PI / 180);
        double margin = KERNEL_SIGMAS * PEAK_SIGMA_KM / kmPerUnit;
        double left = box[0] - margin;
        double top = box[2] - margin;
        double across = box[1] + margin - left;
        double down = box[3] + margin - top;
        double cell = Math.max(Math.max(across, down) / maxCells, MIN_CELL_KM / kmPerUnit);
        return new Grid(left, top, cell, (int) Math.round(across / cell), (int) Math.round(down / cell),
                cell * kmPerUnit);
    }

    /** Widens the box of west, east, north and south in Mercator units to the place. */
    private static void include(double[] box, double longitude, double latitude) {
        double x = mercatorX(longitude);
        double y = mercatorY(latitude);
        box[0] = Math.min(box[0], x);
        box[1] = Math.max(box[1], x);
        box[2] = Math.min(box[2], y);
        box[3] = Math.max(box[3], y);
    }

    /** The trains a day at height 1: the busiest station's. */
    static double busiest(List<StationPeak> stations) {
        return stations.stream().mapToDouble(StationPeak::getTrainsPerDay).max().orElse(0);
    }

    /**
     * The height of each sample, 0 to 1 and a little above where busy stations are close: a square root of the trains
     * a day, or the busiest station would flatten everything else.
     */
    static float[] heights(Grid grid, List<StationPeak> stations, List<TrackStretch> stretches) {
        double busiest = busiest(stations);
        float[] heights = new float[grid.width * grid.height];
        Kernel peak = kernel(PEAK_SIGMA_KM / grid.cellKm);
        for (StationPeak station : stations) {
            double top = Math.sqrt(station.getTrainsPerDay() / busiest);
            stamp(grid, grid.column(station.getLongitude()), grid.row(station.getLatitude()), peak,
                    (index, weight) -> heights[index] = (float) (heights[index] + Math.pow(top * weight, JOIN_POWER)));
        }
        // A plain maximum among the ridges: the stamps along one line overlap and must not add up
        float[] ridges = new float[heights.length];
        Kernel ridge = kernel(RIDGE_SIGMA_KM / grid.cellKm);
        for (TrackStretch stretch : stretches) {
            double top = RIDGE_SHARE * Math.sqrt(stretch.getTrainsPerDay() / busiest);
            along(grid, stretch.getPoints(), (x, y) -> stamp(grid, x, y, ridge, (index, weight) -> {
                if (top * weight > ridges[index]) ridges[index] = (float) (top * weight);
            }));
        }
        for (int i = 0; i < heights.length; i++) {
            heights[i] = (float) Math.pow(heights[i] + Math.pow(ridges[i], JOIN_POWER), 1 / JOIN_POWER);
        }
        return heights;
    }

    /**
     * Lowers the heights to 0 on the water and, over COAST_KM, towards it. A station's own cell always counts as land,
     * as a station on a pier or quay may lie in a cell of water.
     */
    static void flattenWater(Grid grid, float[] heights, boolean[] water, List<StationPeak> stations) {
        int width = grid.width;
        double reach = COAST_KM / grid.cellKm;
        float[] shares = new float[heights.length];
        Arrays.fill(shares, 1);
        for (int i = 0; i < heights.length; i++) {
            if (!water[i]) continue;
            shares[i] = 0;
            if (isWater(water, i - 1) && isWater(water, i + 1) && isWater(water, i - width)
                    && isWater(water, i + width)) {
                continue;
            }
            // The first cell of land is still 0: between it and the water the slope would rise out of the water
            forCellsAround(grid, i % width, i / width, reach + 1, (index, distance) ->
                    shares[index] = (float) Math.min(shares[index], Math.max(0, distance - 1) / reach));
        }
        for (StationPeak station : stations) {
            int x = (int) Math.round(grid.column(station.getLongitude()));
            int y = (int) Math.round(grid.row(station.getLatitude()));
            forCellsAround(grid, x, y, reach, (index, distance) -> {
                if (distance == 0 || !water[index]) {
                    shares[index] = (float) Math.max(shares[index], 1 - distance / reach);
                }
            });
        }
        for (int i = 0; i < heights.length; i++) heights[i] *= shares[i];
    }

    private static boolean isWater(boolean[] water, int index) {
        return index >= 0 && index < water.length && water[index];
    }

    private static void forCellsAround(Grid grid, int x, int y, double reach, Cells cells) {
        int span = (int) Math.ceil(reach);
        for (int row = Math.max(0, y - span); row <= Math.min(grid.height - 1, y + span); row++) {
            for (int column = Math.max(0, x - span); column <= Math.min(grid.width - 1, x + span); column++) {
                double distance = Math.hypot(column - x, row - y);
                if (distance < reach) cells.visit(row * grid.width + column, distance);
            }
        }
    }

    /** Visits points every RIDGE_STEP_CELLS along the line of [lon, lat] points, and its last one. */
    private static void along(Grid grid, float[][] points, BiConsumer<Double, Double> visit) {
        double next = 0;
        double x1 = grid.column(points[0][0]);
        double y1 = grid.row(points[0][1]);
        for (int i = 1; i < points.length; i++) {
            double x2 = grid.column(points[i][0]);
            double y2 = grid.row(points[i][1]);
            double length = Math.hypot(x2 - x1, y2 - y1);
            for (; next < length; next += RIDGE_STEP_CELLS) {
                visit.accept(x1 + (x2 - x1) * next / length, y1 + (y2 - y1) * next / length);
            }
            next -= length;
            x1 = x2;
            y1 = y2;
        }
        visit.accept(x1, y1);
    }

    /** A pointed top and a wide foot read as a mountain, a plain Gaussian as a blob. */
    private static Kernel kernel(double sigma) {
        int radius = (int) Math.ceil(KERNEL_SIGMAS * sigma);
        int size = 2 * radius + 1;
        float[] weights = new float[size * size];
        for (int y = -radius; y <= radius; y++) {
            for (int x = -radius; x <= radius; x++) {
                double distance = Math.hypot(x, y) / sigma;
                if (distance > KERNEL_SIGMAS) continue;
                weights[(y + radius) * size + x + radius] = (float) Math.max(0,
                        0.55 * Math.exp(-1.5 * distance) + 0.45 * Math.exp(-distance * distance / 2) - 0.01);
            }
        }
        return new Kernel(radius, weights);
    }

    private static void stamp(Grid grid, double x, double y, Kernel kernel, Cells cells) {
        int size = 2 * kernel.radius + 1;
        int left = (int) Math.round(x) - kernel.radius;
        int top = (int) Math.round(y) - kernel.radius;
        for (int row = Math.max(0, -top); row < size && top + row < grid.height; row++) {
            for (int column = Math.max(0, -left); column < size && left + column < grid.width; column++) {
                float weight = kernel.weights[row * size + column];
                if (weight > 0) cells.visit((top + row) * grid.width + left + column, weight);
            }
        }
    }

    /**
     * The stations, busiest first, each with the distance to the nearest busier one; the page names a station once
     * that is far enough for its zoom.
     */
    static List<NamedPeak> withAloneKm(List<StationPeak> stations) {
        Map<Integer, List<StationPeak>> busierByCell = new HashMap<>();
        return stations.stream()
                .sorted(Comparator.comparingDouble(StationPeak::getTrainsPerDay).reversed())
                .map(station -> {
                    NamedPeak named = new NamedPeak(station, nearestKm(station, busierByCell));
                    int cell = degreeCell((int) Math.floor(station.getLongitude()),
                            (int) Math.floor(station.getLatitude()));
                    busierByCell.computeIfAbsent(cell, key -> new ArrayList<>()).add(station);
                    return named;
                })
                .toList();
    }

    /** Searches rings of 1° cells around the station until no nearer one can follow. */
    private static double nearestKm(StationPeak station, Map<Integer, List<StationPeak>> stationsByCell) {
        int x = (int) Math.floor(station.getLongitude());
        int y = (int) Math.floor(station.getLatitude());
        double nearest = FAR_KM;
        for (int ring = 0; ring <= MAX_RINGS && (ring - 1) * MIN_KM_PER_CELL_DEGREE < nearest; ring++) {
            for (int dx = -ring; dx <= ring; dx++) {
                // Only the ring's edge: its top and bottom between the two sides
                int step = Math.abs(dx) == ring ? 1 : 2 * ring;
                for (int dy = -ring; dy <= ring; dy += step) {
                    for (StationPeak other : stationsByCell.getOrDefault(degreeCell(x + dx, y + dy), List.of())) {
                        nearest = Math.min(nearest, distanceKm(station.getLongitude(), station.getLatitude(),
                                other.getLongitude(), other.getLatitude()));
                    }
                }
            }
        }
        return nearest;
    }

    private static int degreeCell(int x, int y) {
        return x * 1000 + y;
    }

    /** As {@code distanceKm} of {@code frontend/js/region-rules.js}. */
    private static double distanceKm(double longitude, double latitude, double otherLongitude, double otherLatitude) {
        double east = (longitude - otherLongitude) * Math.cos((latitude + otherLatitude) * Math.PI / 360);
        return Math.hypot(east, latitude - otherLatitude) * KM_PER_DEGREE;
    }

    /** The line's ends and, between them, its points at least minKm apart; points are [lon, lat]. */
    static List<float[]> thinned(float[][] points, double minKm) {
        List<float[]> kept = new ArrayList<>();
        kept.add(points[0]);
        for (int i = 1; i < points.length - 1; i++) {
            float[] last = kept.getLast();
            if (distanceKm(last[0], last[1], points[i][0], points[i][1]) >= minKm) kept.add(points[i]);
        }
        kept.add(points[points.length - 1]);
        return kept;
    }
}
