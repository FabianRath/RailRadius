package com.railradius.service;

/**
 * A box of the grid the packed places lie on ({@code Box} of {@code frontend/js/station-table.js}, with which it must
 * agree to the bit): points at most a metre from the stations.
 */
record PlaceGrid(double west, double south, int rows, int columns) {

    static final double CELL_WIDTH_DEGREES = 4;
    static final double CELL_HEIGHT_DEGREES = 2.5;
    private static final double DEGREE_M = 111_320;
    // A point moves by half a step's diagonal at most: 1 m
    private static final double STEP_M = 1.414;
    private static final double STEP_DEGREES = STEP_M / DEGREE_M;
    // The stations of so many degrees of latitude share how wide a step of longitude is
    private static final int BAND_STEPS = 40_000;

    static PlaceGrid of(double west, double south, double east, double north) {
        int rows = (int) Math.floor((north - south) / STEP_DEGREES) + 2;
        // Steps of longitude are narrowest in degrees at the equator, which the box may hold between its ends
        double narrowest = south < 0 && north > 0 ? STEP_DEGREES
                : Math.min(columnDegrees(south, 0), columnDegrees(south, rows));
        return new PlaceGrid(west, south, rows, (int) Math.floor((east - west) / narrowest) + 2);
    }

    /** The cell of a region with these bounds; cells are numbered row by row from its south-west. */
    static PlaceGrid ofCell(double[] bounds, int cell) {
        int across = across(bounds);
        double west = (column(bounds[0]) + cell % across) * CELL_WIDTH_DEGREES;
        double south = (line(bounds[1]) + cell / across) * CELL_HEIGHT_DEGREES;
        return of(west, south, west + CELL_WIDTH_DEGREES, south + CELL_HEIGHT_DEGREES);
    }

    /** How many cells the region with these bounds has. */
    static int cellCount(double[] bounds) {
        return across(bounds) * (line(bounds[3]) - line(bounds[1]) + 1);
    }

    /** The cell of the region that holds the place. */
    static int cellOf(double[] bounds, double latitude, double longitude) {
        return (line(latitude) - line(bounds[1])) * across(bounds) + column(longitude) - column(bounds[0]);
    }

    int row(double latitude) {
        return (int) Math.round((latitude - south) / STEP_DEGREES);
    }

    int column(double longitude, int row) {
        return (int) Math.round((longitude - west) / columnDegrees(south, row));
    }

    double latitudeOf(int row) {
        return south + row * STEP_DEGREES;
    }

    double longitudeOf(int column, int row) {
        return west + column * columnDegrees(south, row);
    }

    private static int column(double longitude) {
        return (int) Math.floor(longitude / CELL_WIDTH_DEGREES);
    }

    private static int line(double latitude) {
        return (int) Math.floor(latitude / CELL_HEIGHT_DEGREES);
    }

    private static int across(double[] bounds) {
        return column(bounds[2]) - column(bounds[0]) + 1;
    }

    private static double columnDegrees(double south, int row) {
        return STEP_DEGREES / cosine(south + (Math.floorDiv(row, BAND_STEPS) + 0.5) * BAND_STEPS * STEP_DEGREES);
    }

    /** Of basic arithmetic, which every browser rounds alike. */
    static double cosine(double degrees) {
        double x = degrees * 0.017453292519943295;
        double term = 1;
        double sum = 1;
        for (int i = 1; i < 14; i++) {
            term *= -x * x / ((2 * i - 1) * 2 * i);
            sum += term;
        }
        return sum;
    }
}
