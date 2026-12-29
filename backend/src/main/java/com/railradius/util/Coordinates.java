package com.railradius.util;

public final class Coordinates {

    public static final double METERS_PER_DEGREE_LATITUDE = 111_320;

    private Coordinates() {}

    /** How many meters a degree of longitude spans at this latitude. */
    public static double metersPerDegreeLongitude(double latitude) {
        return METERS_PER_DEGREE_LATITUDE * Math.cos(Math.toRadians(latitude));
    }

    /** Ground distance, flat-earth approximation: exact enough within a few km. */
    public static double distanceMeters(double lat1, double lon1, double lat2, double lon2) {
        double dLatMeters = (lat1 - lat2) * METERS_PER_DEGREE_LATITUDE;
        double dLonMeters = (lon1 - lon2) * METERS_PER_DEGREE_LATITUDE * Math.cos(Math.toRadians((lat1 + lat2) / 2));
        return Math.hypot(dLatMeters, dLonMeters);
    }

    /** Where the segment from a to b comes closest to the point: 0 at a, 1 at b. In any flat unit. */
    public static double shareAlongSegment(double x, double y, double ax, double ay, double bx, double by) {
        double dx = bx - ax;
        double dy = by - ay;
        double lengthSquared = dx * dx + dy * dy;
        return lengthSquared == 0 ? 0 : Math.clamp(((x - ax) * dx + (y - ay) * dy) / lengthSquared, 0, 1);
    }

    /** How far the point is from the segment from a to b, in the same flat unit. */
    public static double distanceToSegment(double x, double y, double ax, double ay, double bx, double by) {
        double share = shareAlongSegment(x, y, ax, ay, bx, by);
        return Math.hypot(x - (ax + share * (bx - ax)), y - (ay + share * (by - ay)));
    }

    /** Cheap proximity check: both the latitude and the longitude differ by less than {@code thresholdDeg}. */
    public static boolean areNear(double lat1, double lon1, double lat2, double lon2, double thresholdDeg) {
        return Math.abs(lat1 - lat2) < thresholdDeg && Math.abs(lon1 - lon2) < thresholdDeg;
    }
}
