package com.railradius.service;

import com.railradius.util.Coordinates;

import java.util.Collection;
import java.util.List;
import java.util.Objects;

/** A served station of a feed or a store, for comparing two versions by where their stations are, not by their IDs. */
record ServedPlace(String id, String name, double latitude, double longitude) {

    // Stops move by a few hundred metres between versions (a platform's position, then the building's)
    static final double SAME_PLACE_METERS = 500;
    // Feeds correct positions: 27 of Finland's 423 stations moved by 0.5-4 km in one update
    private static final double MAX_MOVE_METERS = 5000;
    // ~11 km of latitude, and at least MAX_MOVE_METERS of longitude up to 60° north
    private static final double CELL_SIZE_DEG = 0.1;
    private static final double MIN_NAME_SIMILARITY = 0.4;
    private static final StationNameMatcher NAMES = new StationNameMatcher();

    /** The places of {@code before} with none of {@code after} within 500 m, nor one of the same ID or name near. */
    static List<ServedPlace> lost(Collection<ServedPlace> before, Collection<ServedPlace> after) {
        PointGrid<ServedPlace> grid = grid(after);
        return before.stream()
                .filter(place -> grid.near(place.latitude, place.longitude).stream()
                        .noneMatch(other -> place.metersTo(other) <= SAME_PLACE_METERS || isMoved(place, other)))
                .toList();
    }

    /** The places of {@code before} that {@code after} has under the same ID or name, but 500 m to 5 km away. */
    static long movedCount(Collection<ServedPlace> before, Collection<ServedPlace> after) {
        PointGrid<ServedPlace> grid = grid(after);
        return before.stream().filter(place -> {
            List<ServedPlace> near = grid.near(place.latitude, place.longitude);
            return near.stream().noneMatch(other -> place.metersTo(other) <= SAME_PLACE_METERS)
                    && near.stream().anyMatch(other -> isMoved(place, other));
        }).count();
    }

    private static boolean isMoved(ServedPlace place, ServedPlace other) {
        return (place.id.equals(other.id) || Objects.equals(place.name, other.name))
                && place.metersTo(other) <= MAX_MOVE_METERS;
    }

    static PointGrid<ServedPlace> grid(Collection<ServedPlace> places) {
        return new PointGrid<>(places, CELL_SIZE_DEG, ServedPlace::latitude, ServedPlace::longitude);
    }

    boolean isNamedLike(ServedPlace other) {
        return NAMES.similarity(name, other.name) >= MIN_NAME_SIMILARITY;
    }

    double metersTo(ServedPlace other) {
        return Coordinates.distanceMeters(latitude, longitude, other.latitude, other.longitude);
    }
}
