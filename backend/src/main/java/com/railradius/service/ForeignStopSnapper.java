package com.railradius.service;

import com.railradius.model.Station;
import com.railradius.util.Coordinates;
import com.railradius.util.StopIds;
import lombok.extern.slf4j.Slf4j;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.function.Predicate;
import java.util.function.ToDoubleFunction;

/**
 * Merges a feed's stops abroad into the local feed's station. A feed's home country is where most of its stations
 * lie. A stop in another country (a cross-border train's last stops) is a station that country's own feed has too,
 * under whatever name, so it is folded into a station of a feed at home there: the nearest of the same name, as some
 * feeds' coordinates are a few km off, else the nearest one, if it is close enough. Never into a station that one of
 * its trains calls at too. A stop whose station number (DHID, {@code de:14521:55988}) is the home country's lies there,
 * whatever side of a border river its coordinates are on.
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

    private record Snap(Station stop, Station local, double distanceMeters) {}

    /**
     * Merges every foreign stop with a local station in reach into it, the nearest first; returns how many. The
     * stations come in ID order.
     */
    static int snap(List<Station> stations, Predicate<Station> isPassengerStop, StationNameMatcher nameMatcher,
                    StationMerges merges) {
        Map<String, String> homeBySource = HomeCountries.bySource(stations);
        PointGrid<Station> grid = new PointGrid<>(stations, SNAP_CELL_SIZE_DEG, Station::getLatitude,
                Station::getLongitude);
        List<Snap> snaps = new ArrayList<>();
        for (Station stop : stations) {
            String country = stop.getCountry();
            String home = homeBySource.get(StopIds.source(stop.getId()));
            if (country == null || home == null || country.equals(home)) continue;
            if (merges.isAlias(stop) || isNumberedIn(home, stop)) continue;
            // Already one with the local station (#78): snapping it would move both onto a neighbour
            if (merges.members(stop).stream()
                    .anyMatch(member -> country.equals(homeBySource.get(StopIds.source(member.getId()))))) {
                continue;
            }
            localStation(stop, country, isPassengerStop, grid, homeBySource, merges, nameMatcher)
                    .ifPresent(local -> snaps.add(new Snap(stop, local, distanceMeters(stop, local))));
        }
        snaps.sort(Comparator.comparingDouble(Snap::distanceMeters));
        int snapped = 0;
        for (Snap snap : snaps) {
            Station stop = snap.stop();
            // Itself abroad for its feed, the local station can have been merged by now
            Station local = merges.stationOf(snap.local());
            if (local == stop || merges.shareTrip(stop, local)) continue;
            merges.mergeInto(stop, local);
            snapped++;
            log.info("  SNAPPED: '{}' ({}) -> '{}' ({})", stop.getId(), stop.getName(), local.getId(), local.getName());
        }
        return snapped;
    }

    private static boolean isNumberedIn(String country, Station stop) {
        return StopIds.rawId(stop.getId()).matches(country.toLowerCase(Locale.ROOT) + ":\\d{2,}:.*");
    }

    /** The nearest local station of the same name, else the nearest one within the snap distance. */
    private static Optional<Station> localStation(Station stop, String country, Predicate<Station> isPassengerStop,
                                                  PointGrid<Station> grid,
                                                  Map<String, String> homeBySource, StationMerges merges,
                                                  StationNameMatcher nameMatcher) {
        ToDoubleFunction<Station> distance = candidate -> distanceMeters(stop, candidate);
        List<Station> local = grid.near(stop.getLatitude(), stop.getLongitude()).stream()
                .filter(candidate -> country.equals(homeBySource.get(StopIds.source(candidate.getId()))))
                .filter(candidate -> !merges.isAlias(candidate))
                .filter(candidate -> distance.applyAsDouble(candidate) <= MAX_SAME_NAME_SNAP_DISTANCE_METERS)
                .filter(isPassengerStop)
                .sorted(Comparator.comparingDouble(distance))
                .toList();
        return local.stream()
                .filter(candidate -> nameMatcher.sameName(stop.getName(), candidate.getName()))
                .findFirst()
                .or(() -> local.stream().findFirst()
                        .filter(nearest -> distance.applyAsDouble(nearest) <= MAX_SNAP_DISTANCE_METERS));
    }

    private static double distanceMeters(Station stop, Station other) {
        return Coordinates.distanceMeters(stop.getLatitude(), stop.getLongitude(), other.getLatitude(),
                other.getLongitude());
    }
}
