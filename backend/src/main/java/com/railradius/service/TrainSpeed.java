package com.railradius.service;

/** What no train runs faster than, for the loader and {@link StationSanity}. */
final class TrainSpeed {

    // Faster than any scheduled train (the fastest run ~350 km/h)
    static final double MAX_KMH = 400;
    // Shorter edges are left alone: a few minutes off in the times or a zero-minute hop make any short edge "fast"
    static final double MIN_CHECKED_METERS = 20_000;
    private static final double METERS_PER_KM = 1000;
    private static final double SECONDS_PER_HOUR = 3600;

    private TrainSpeed() {}

    /**
     * Whether a train covering the distance in that time runs faster than any train, by the same limits as the
     * {@code speed} rule of {@link StationSanity}; the loader drops a trip with such a hop (#244: placeholder times of
     * one minute per stop).
     */
    static boolean fasterThanAnyTrain(double distanceMeters, int seconds) {
        return distanceMeters >= MIN_CHECKED_METERS && seconds >= 0 && kmh(distanceMeters, seconds) > MAX_KMH;
    }

    static double kmh(double distanceMeters, int seconds) {
        return seconds == 0 ? Double.POSITIVE_INFINITY : distanceMeters / METERS_PER_KM / (seconds / SECONDS_PER_HOUR);
    }
}
