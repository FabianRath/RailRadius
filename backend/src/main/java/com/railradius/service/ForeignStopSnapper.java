package com.railradius.service;

import com.railradius.model.Station;
import com.railradius.util.Coordinates;
import com.railradius.util.StopIds;
import lombok.extern.slf4j.Slf4j;

import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Function;

/**
 * Merges a feed's stops abroad into the local feed's station. A feed's home country is where most of its stations
 * lie. A stop in another country (a cross-border train's last stops) is a station that country's own feed has too,
 * under whatever name, so it is folded into the nearest station of a feed at home there, if one is close enough.
 * Farther away only a station of the same name will do, as some feeds' coordinates are a few km off.
 */
@Slf4j
final class ForeignStopSnapper {

    // Covers the gap between a foreign feed's stop and the local station (platform vs. building, rough coordinates)
    private static final double MAX_SNAP_DISTANCE_METERS = 1000;
    // The farthest same-name station on the full data is 4.2 km (Forbach, German feed vs French feed; B30)
    private static final double MAX_SAME_NAME_SNAP_DISTANCE_METERS = 5000;
    // 0.15° of longitude is still ~5.7 km at 70°N, so the 3×3 cell block covers the snap distances everywhere
    private static final double SNAP_CELL_SIZE_DEG = 0.15;

    private ForeignStopSnapper() {}

    /** Adds alias → local station for every foreign stop with a local station in reach; returns how many. */
    static int snap(Collection<Station> stations, StationNameMatcher nameMatcher,
                    Map<String, String> aliasToCanonical) {
        Map<String, String> homeBySource = HomeCountries.bySource(stations);
        PointGrid<Station> grid = new PointGrid<>(stations, SNAP_CELL_SIZE_DEG, Station::getLatitude,
                Station::getLongitude);
        Map<String, Set<String>> mergedHomes = homesMergedInto(aliasToCanonical, homeBySource);

        int snapped = 0;
        for (Station stop : stations) {
            String country = stop.getCountry();
            String home = homeBySource.get(StopIds.source(stop.getId()));
            if (country == null || home == null || country.equals(home)) continue;
            if (aliasToCanonical.containsKey(stop.getId())) continue;
            // Already one with the local station (#78): snapping it would move both onto a neighbour
            if (mergedHomes.getOrDefault(stop.getId(), Set.of()).contains(country)) continue;
            Optional<Station> local = localStation(stop, country, grid, homeBySource, aliasToCanonical, nameMatcher);
            if (local.isEmpty()) continue;
            aliasToCanonical.put(stop.getId(), local.get().getId());
            snapped++;
            log.info("  SNAPPED: '{}' ({}) -> '{}' ({})",
                    stop.getId(), stop.getName(), local.get().getId(), local.get().getName());
        }
        return snapped;
    }

    /** Per station, the home countries of the feeds whose stations an earlier rule merged into it. */
    private static Map<String, Set<String>> homesMergedInto(Map<String, String> aliasToCanonical,
                                                            Map<String, String> homeBySource) {
        Map<String, Set<String>> homesByCanonical = new HashMap<>();
        aliasToCanonical.forEach((alias, canonical) -> {
            String home = homeBySource.get(StopIds.source(alias));
            if (home != null) homesByCanonical.computeIfAbsent(canonical, k -> new HashSet<>()).add(home);
        });
        return homesByCanonical;
    }

    /** The nearest local station within the snap distance, else the nearest one of the same name farther away. */
    private static Optional<Station> localStation(Station stop, String country, PointGrid<Station> grid,
                                                  Map<String, String> homeBySource,
                                                  Map<String, String> aliasToCanonical,
                                                  StationNameMatcher nameMatcher) {
        Function<Station, Double> distanceMeters = candidate -> Coordinates.distanceMeters(
                stop.getLatitude(), stop.getLongitude(), candidate.getLatitude(), candidate.getLongitude());
        List<Station> local = grid.near(stop.getLatitude(), stop.getLongitude()).stream()
                .filter(candidate -> country.equals(homeBySource.get(StopIds.source(candidate.getId()))))
                .filter(candidate -> !aliasToCanonical.containsKey(candidate.getId()))
                .filter(candidate -> distanceMeters.apply(candidate) <= MAX_SAME_NAME_SNAP_DISTANCE_METERS)
                .sorted(Comparator.comparing(distanceMeters))
                .toList();
        if (local.isEmpty()) return Optional.empty();
        if (distanceMeters.apply(local.getFirst()) <= MAX_SNAP_DISTANCE_METERS) return Optional.of(local.getFirst());
        return local.stream()
                .filter(candidate -> nameMatcher.sameName(stop.getName(), candidate.getName()))
                .findFirst();
    }
}
