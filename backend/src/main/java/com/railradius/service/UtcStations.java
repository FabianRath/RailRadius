package com.railradius.service;

import com.railradius.model.Station;
import com.railradius.util.Coordinates;
import lombok.extern.slf4j.Slf4j;

import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.Collection;
import java.util.Comparator;
import java.util.List;

/**
 * Gives the stations of a feed in UTC the zone of the nearest station of a feed with a local one: no station's clocks
 * show UTC. The trains' times are right, {@link FeedClock} moves them from UTC like from any zone.
 */
@Slf4j
final class UtcStations {

    private UtcStations() {}

    static void giveLocalZones(Collection<Station> stations) {
        List<Station> inUtc = stations.stream().filter(UtcStations::isUtc).toList();
        if (inUtc.isEmpty()) return;
        List<Station> local = stations.stream().filter(station -> !isUtc(station)).toList();
        for (Station station : inUtc) {
            local.stream().min(Comparator.comparingDouble(other -> distanceMeters(station, other)))
                    .ifPresent(nearest -> station.setTimeZone(nearest.getTimeZone()));
        }
        log.info("  Stations in UTC given their neighbour's zone: {}", inUtc.size());
    }

    private static boolean isUtc(Station station) {
        return station.getTimeZone() != null
                && ZoneId.of(station.getTimeZone()).normalized().equals(ZoneOffset.UTC);
    }

    private static double distanceMeters(Station a, Station b) {
        return Coordinates.distanceMeters(a.getLatitude(), a.getLongitude(), b.getLatitude(), b.getLongitude());
    }
}
