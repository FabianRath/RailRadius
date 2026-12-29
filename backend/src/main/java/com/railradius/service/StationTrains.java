package com.railradius.service;

import com.railradius.model.Station;
import com.railradius.util.GtfsTime;

import java.util.ArrayList;
import java.util.BitSet;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.IntStream;

/**
 * The stations of one store with their trains of the coming 4 weeks, for {@link StationChanges} to compare with those
 * of another store: small enough to keep both. A train is known at a station by the minutes of the leg it comes on and
 * of the one it goes on, so the same one is found in a store with other station and trip IDs, also where one of the two
 * legs ends elsewhere there: a train that was cut, or that called twice at what was one station.
 */
final class StationTrains {

    // Reaches as far as the farthest merge of two feeds' stations (StationDeduplicator, ForeignStopSnapper)
    private static final double SAME_PLACE_METERS = 5000;
    // The timetables of two loads differ; a platform or a feed's copy still keeps most of its trains
    private static final double MIN_SAME_TRAINS = 0.5;
    // A main station and its underground platforms lie up to 280 m apart
    private static final double NEAR_METERS = 400;
    private static final double GRID_CELL_DEG = 0.1;
    private static final StationNameMatcher NAME_MATCHER = new StationNameMatcher();

    /** Two stations of one store. */
    record Pair(int station, int other) {}

    private final Station[] stations;
    private final Map<String, Integer> indexById = new HashMap<>();
    // Per stop event of a trip that runs: its trip, its station, the legs it comes and goes on (0 for none) and on how
    // many of the days it runs
    private final int[] eventTrip;
    private final int[] eventStation;
    private final int[] eventLegIn;
    private final int[] eventLegOut;
    private final byte[] eventDays;
    private final double[] trainsPerDay;

    /** {@code stations} by the store's index; {@code tripDays} are the days of each trip as bits. */
    StationTrains(TimetableStore store, Station[] stations, int[] tripDays) {
        this.stations = stations;
        int count = IntStream.range(0, store.tripCount()).filter(trip -> tripDays[trip] != 0)
                .map(trip -> store.endEvent(trip) - store.firstEvent(trip)).sum();
        eventTrip = new int[count];
        eventStation = new int[count];
        eventLegIn = new int[count];
        eventLegOut = new int[count];
        eventDays = new byte[count];
        trainsPerDay = new double[stations.length];
        int next = 0;
        for (int trip = 0; trip < store.tripCount(); trip++) {
            if (tripDays[trip] == 0) continue;
            for (int event = store.firstEvent(trip); event < store.endEvent(trip); event++) {
                eventTrip[next] = trip;
                eventStation[next] = store.station(event);
                eventLegIn[next] = event > store.firstEvent(trip) ? leg(store, event - 1) : 0;
                // Another number than the same leg has where it arrives
                eventLegOut[next] = event + 1 < store.endEvent(trip) ? -leg(store, event) : 0;
                eventDays[next] = (byte) Integer.bitCount(tripDays[trip]);
                trainsPerDay[eventStation[next]] += (double) eventDays[next] / StoreFacts.DAYS;
                next++;
            }
        }
        for (int i = 0; i < stations.length; i++) {
            if (trainsPerDay[i] > 0 && stations[i] != null && stations[i].hasCoordinates()) {
                indexById.put(stations[i].getId(), i);
            }
        }
    }

    /** The minutes of the day at which the leg from the event leaves and arrives, as one number; 0 without a leg. */
    private static int leg(TimetableStore store, int event) {
        if (!store.hasLeg(event)) return 0;
        return 1 + GtfsTime.minuteOfDay(store.departureSeconds(event)) * GtfsTime.MINUTES_PER_DAY
                + GtfsTime.minuteOfDay(store.arrivalSeconds(event + 1));
    }

    /** The IDs of the stations with trains. */
    Set<String> ids() {
        return Collections.unmodifiableSet(indexById.keySet());
    }

    Station station(int index) {
        return stations[index];
    }

    int index(String id) {
        return indexById.get(id);
    }

    double trainsPerDay(int index) {
        return trainsPerDay[index];
    }

    /**
     * For each of these stations of ours, the station of the other store that has most of its trains, if that is at
     * least {@link #MIN_SAME_TRAINS} of them. Stations for which there is none are left out.
     */
    Map<Integer, Integer> sameTrainsIn(StationTrains other, Collection<Integer> ours) {
        BitSet asked = new BitSet();
        ours.forEach(asked::set);
        Map<Integer, Set<Integer>> stationsByLeg = new HashMap<>();
        // Counted in legs and days, as is what another station shares of them
        int[] legDays = new int[stations.length];
        for (int event = 0; event < eventStation.length; event++) {
            int station = eventStation[event];
            if (!asked.get(station)) continue;
            for (int leg : legs(event)) {
                if (leg == 0) continue;
                stationsByLeg.computeIfAbsent(leg, key -> new HashSet<>()).add(station);
                legDays[station] += eventDays[event];
            }
        }
        Map<Pair, Integer> shared = new HashMap<>();
        for (int event = 0; event < other.eventStation.length; event++) {
            int there = other.eventStation[event];
            for (int leg : other.legs(event)) {
                for (int station : stationsByLeg.getOrDefault(leg, Set.of())) {
                    if (meters(stations[station], other.stations[there]) <= SAME_PLACE_METERS) {
                        shared.merge(new Pair(station, there), (int) other.eventDays[event], Integer::sum);
                    }
                }
            }
        }
        Map<Integer, Integer> best = new HashMap<>();
        shared.entrySet().stream()
                .filter(pair -> pair.getValue() >= MIN_SAME_TRAINS * legDays[pair.getKey().station()])
                .sorted(Map.Entry.<Pair, Integer>comparingByValue().reversed()
                        .thenComparing(pair -> pair.getKey().other()))
                .forEach(pair -> best.putIfAbsent(pair.getKey().station(), pair.getKey().other()));
        return best;
    }

    private int[] legs(int event) {
        return new int[] {eventLegIn[event], eventLegOut[event]};
    }

    /** Stations near each other where one's name has all the words of the other's, and no trip calls at both. */
    List<Pair> nearAndAlike() {
        List<Integer> served = indexById.values().stream().sorted().toList();
        PointGrid<Integer> grid = new PointGrid<>(served, GRID_CELL_DEG, index -> stations[index].getLatitude(),
                index -> stations[index].getLongitude());
        List<Pair> pairs = new ArrayList<>();
        for (int station : served) {
            Station here = stations[station];
            for (int other : grid.near(here.getLatitude(), here.getLongitude())) {
                if (other > station && meters(here, stations[other]) <= NEAR_METERS
                        && NAME_MATCHER.oneContainsTheOther(here.getName(), stations[other].getName())) {
                    pairs.add(new Pair(station, other));
                }
            }
        }
        Set<Integer> paired = new HashSet<>();
        pairs.forEach(pair -> {
            paired.add(pair.station());
            paired.add(pair.other());
        });
        // Sets, not bits by trip: a bit set is as long as the highest trip number at its station
        Map<Integer, Set<Integer>> trips = new HashMap<>();
        for (int event = 0; event < eventStation.length; event++) {
            if (!paired.contains(eventStation[event])) continue;
            trips.computeIfAbsent(eventStation[event], station -> new HashSet<>()).add(eventTrip[event]);
        }
        pairs.removeIf(pair -> !Collections.disjoint(trips.get(pair.station()), trips.get(pair.other())));
        return pairs;
    }

    static double meters(Station station, Station other) {
        if (station == null || other == null || !station.hasCoordinates() || !other.hasCoordinates()) {
            return Double.MAX_VALUE;
        }
        return station.metersTo(other);
    }
}
