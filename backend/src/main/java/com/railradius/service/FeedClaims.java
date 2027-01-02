package com.railradius.service;

import com.railradius.model.Station;
import com.railradius.service.MergedTrips.Trip;
import com.railradius.util.StopIds;

import java.util.BitSet;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * Which feed to believe about a train that several have ({@link TrainCopies}): at a station the one at home in its
 * country ({@link HomeCountries}), as a railway knows its own timetable and is late with its neighbour's changes. A
 * feed at home in no country is a single operator's own (Eurostar's) and knows all of its trains.
 */
final class FeedClaims {

    private final RailNetwork network;
    private final Map<String, String> homeBySource = new HashMap<>();
    private final Set<String> operatorsOwn = new HashSet<>();

    FeedClaims(RailNetwork network) {
        this.network = network;
        Map<String, BitSet> stationsBySource = new HashMap<>();
        for (TripColumns trips : network.trips()) {
            BitSet stations = stationsBySource.computeIfAbsent(trips.source(), k -> new BitSet());
            for (int stop = 0; stop < trips.stopCount(); stop++) stations.set(trips.station(stop));
        }
        stationsBySource.forEach((source, stations) -> {
            List<String> countries = stations.stream().mapToObj(network::station).map(Station::getCountry)
                    .filter(Objects::nonNull).toList();
            HomeCountries.of(source, countries).ifPresentOrElse(home -> homeBySource.put(source, home), () -> {
                if (!countries.isEmpty()) operatorsOwn.add(source);
            });
        });
    }

    /** The feeds a trip with this ID is made of: several for a joined train. */
    static Set<String> sources(String tripId) {
        Set<String> sources = new HashSet<>();
        for (String part : tripId.split(ThroughTrains.ANY_SEPARATOR)) {
            // A raw ID can hold a separator too
            if (!StopIds.source(part).equals(part)) sources.add(StopIds.source(part));
        }
        return sources;
    }

    /** Whether one of the feeds is at home where the station is, or is its operator's own. */
    boolean isAtHome(Set<String> sources, int station) {
        String country = network.station(station).getCountry();
        return sources.stream().anyMatch(source -> operatorsOwn.contains(source)
                || country != null && country.equals(homeBySource.get(source)));
    }

    /** Whether one of the feeds is its operator's own, so its trains begin and end where it says. */
    boolean knowWholeTrain(Set<String> sources) {
        return sources.stream().anyMatch(operatorsOwn::contains);
    }

    /** Whether the first of two trips with the same stops is to name them both: no if only the second has a number. */
    boolean isBetterKnown(Trip trip, Trip alike) {
        if (trip.info().trainNumber() == null && alike.info().trainNumber() != null) return false;
        return stopsAtHome(trip, sources(trip.tripId())) > stopsAtHome(alike, sources(alike.tripId()));
    }

    boolean isOnlyAtHome(Trip trip) {
        return stopsAtHome(trip, sources(trip.tripId())) == trip.stopCount();
    }

    /** At how many of its stops a trip's feeds are at home. */
    int stopsAtHome(Trip trip, Set<String> sources) {
        int count = 0;
        for (int stop = 0; stop < trip.stopCount(); stop++) {
            if (isAtHome(sources, trip.station(stop))) count++;
        }
        return count;
    }
}
