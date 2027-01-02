package com.railradius.service;

import com.railradius.model.Station;
import com.railradius.util.ResourceLines;
import com.railradius.util.StopIds;
import lombok.extern.slf4j.Slf4j;

import java.util.Arrays;
import java.util.BitSet;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Gives a store its {@link ChangeTimes} (#422) as change-times.txt says. A change at a station takes at least the value
 * its country's railway publishes (the feeds the file names, or a value of its own for what no feed has), else
 * {@link #UNPUBLISHED_MINUTES}. Two kinds of departures take longer, as check-in does ({@link ChangeTimes}): a train
 * to or from Great Britain across the Channel, one that calls in Great Britain and on the continent, at its stops
 * before it first calls on the other side (Ireland is neither, so trains between Belfast and Dublin have none); and a
 * train of a feed whose values hold for its own trains only, such as OUIGO España's.
 */
@Slf4j
final class ChangeTimeRules {

    static final int UNPUBLISHED_MINUTES = 5;
    private static final String RESOURCE = "/change-times.txt";
    private static final String ALL_OTHER_STATIONS = "default";
    private static final String GREAT_BRITAIN = "GB";
    private static final String IRELAND = "IE";
    // The sides of the Channel a station can be on
    private static final byte NEITHER = 0;
    private static final byte BRITAIN = 1;
    private static final byte CONTINENT = 2;

    // Per feed the countries whose stations it gives the minimum of, for every train or for its own trains only
    private final Map<String, Set<String>> countriesBySource = new HashMap<>();
    private final Map<String, Set<String>> ownTrainCountries = new HashMap<>();
    // By station ID, and the check-in also for every other station under "default"
    private final Map<String, Integer> stationMinutes = new HashMap<>();
    private final Map<String, Integer> checkInMinutes = new HashMap<>();

    ChangeTimeRules() {
        ResourceLines.read(RESOURCE).forEach(this::add);
        if (!checkInMinutes.containsKey(ALL_OTHER_STATIONS)) {
            throw new IllegalStateException("No default check-in in " + RESOURCE);
        }
    }

    // Format: feed;source;countries  own-trains;source;countries  station;stop ID;minutes
    // check-in;stop ID or default;minutes
    private void add(String line) {
        List<String> fields = ResourceLines.fields(line);
        if (fields.size() != 3) throw new IllegalStateException("Invalid change time: " + line);
        switch (fields.get(0)) {
            case "feed" -> countriesBySource.put(fields.get(1), Set.of(fields.get(2).split(",")));
            case "own-trains" -> ownTrainCountries.put(fields.get(1), Set.of(fields.get(2).split(",")));
            case "station" -> {
                if (stationMinutes.put(fields.get(1), Integer.parseInt(fields.get(2))) != null) {
                    throw new IllegalStateException("Change time of a station given twice: " + line);
                }
            }
            case "check-in" -> checkInMinutes.put(fields.get(1), Integer.parseInt(fields.get(2)));
            default -> throw new IllegalStateException("Invalid change time: " + line);
        }
    }

    /** The change times of the store, whose stations are those of the merged network. */
    ChangeTimes of(TimetableStore store, RailNetwork network) {
        ChangeTimes times = ChangeTimes.none(store.stations().size(), store.eventCount());
        fillStationMinutes(store, network, times.stationMinutes());
        BitSet departures = fillCheckIn(store, network, times.checkInMinutes());
        markOwnTrains(store, network, times, departures);
        long[] words = departures.toLongArray();
        System.arraycopy(words, 0, times.checkInDepartures(), 0, words.length);
        log.info("Departures with check-in: {}", departures.cardinality());
        return times;
    }

    private void fillStationMinutes(TimetableStore store, RailNetwork network, byte[] minutes) {
        int[] published = publishedMinutes(store, network, countriesBySource);
        stationMinutes.forEach((stopId, value) -> {
            int station = indexOf(store, network, stopId);
            if (station >= 0) published[station] = value;
        });
        for (int station = 0; station < minutes.length; station++) {
            int value = published[station] > 0 ? published[station] : UNPUBLISHED_MINUTES;
            minutes[station] = (byte) Math.min(ChangeTimes.MAX_MINUTES, value);
        }
        log.info("Change times: {} stations have a published minimum, {} of them over {} minutes",
                Arrays.stream(published).filter(value -> value > 0).count(),
                Arrays.stream(published).filter(value -> value > UNPUBLISHED_MINUTES).count(), UNPUBLISHED_MINUTES);
    }

    /** Per station the largest value of one of its stops that a feed listed for its country publishes, else 0. */
    private static int[] publishedMinutes(TimetableStore store, RailNetwork network,
                                          Map<String, Set<String>> countriesBySource) {
        int[] published = new int[store.stations().size()];
        network.publishedChangeMinutes().forEach((stopId, value) -> {
            int station = store.stations().indexOf(network.stationOf(stopId)).orElse(-1);
            if (station < 0) return;
            String country = countryOf(store, network, station);
            boolean counts = country != null
                    && countriesBySource.getOrDefault(StopIds.source(stopId), Set.of()).contains(country);
            if (counts) published[station] = Math.max(published[station], value);
        });
        return published;
    }

    /** Marks the departures with check-in and gives their stations its minutes. */
    private BitSet fillCheckIn(TimetableStore store, RailNetwork network, byte[] minutes) {
        byte[] sides = sides(store, network);
        int[] ownMinutes = new int[store.stations().size()];
        checkInMinutes.forEach((stopId, value) -> {
            if (ALL_OTHER_STATIONS.equals(stopId)) return;
            int station = indexOf(store, network, stopId);
            if (station >= 0) ownMinutes[station] = value;
        });
        int otherMinutes = checkInMinutes.get(ALL_OTHER_STATIONS);
        BitSet departures = new BitSet(store.eventCount());
        for (int trip = 0; trip < store.tripCount(); trip++) {
            int crossing = firstEventAcross(store, trip, sides);
            for (int event = store.firstEvent(trip); event < crossing; event++) {
                int station = store.station(event);
                if (sides[station] == NEITHER || !store.hasLeg(event)) continue;
                departures.set(event);
                int value = ownMinutes[station] > 0 ? ownMinutes[station] : otherMinutes;
                minutes[station] = (byte) Math.min(ChangeTimes.MAX_MINUTES, value);
            }
        }
        return departures;
    }

    /**
     * Marks, as departures with check-in, those of the trains of each feed whose values hold for its own trains only,
     * at the stations it publishes one for.
     */
    private void markOwnTrains(TimetableStore store, RailNetwork network, ChangeTimes times, BitSet departures) {
        ownTrainCountries.forEach((source, countries) -> {
            int[] own = publishedMinutes(store, network, Map.of(source, countries));
            for (int trip = 0; trip < store.tripCount(); trip++) {
                if (!StopIds.source(store.tripId(trip)).equals(source)) continue;
                for (int event = store.firstEvent(trip); event < store.endEvent(trip); event++) {
                    int station = store.station(event);
                    if (own[station] == 0 || !store.hasLeg(event)) continue;
                    departures.set(event);
                    int minutes = Math.max(times.checkInMinutes(station), own[station]);
                    times.checkInMinutes()[station] = (byte) Math.min(ChangeTimes.MAX_MINUTES, minutes);
                }
            }
        });
    }

    /** The trip's first event on the other side of the Channel than its stops before; its first if it never crosses. */
    private static int firstEventAcross(TimetableStore store, int trip, byte[] sides) {
        byte side = NEITHER;
        for (int event = store.firstEvent(trip); event < store.endEvent(trip); event++) {
            byte here = sides[store.station(event)];
            if (here == NEITHER) continue;
            if (side != NEITHER && here != side) return event;
            side = here;
        }
        return store.firstEvent(trip);
    }

    private static byte[] sides(TimetableStore store, RailNetwork network) {
        byte[] sides = new byte[store.stations().size()];
        for (int station = 0; station < sides.length; station++) {
            String country = countryOf(store, network, station);
            if (country == null || IRELAND.equals(country)) continue;
            sides[station] = GREAT_BRITAIN.equals(country) ? BRITAIN : CONTINENT;
        }
        return sides;
    }

    private static String countryOf(TimetableStore store, RailNetwork network, int station) {
        Station found = network.getStation(store.stations().id(station));
        return found == null ? null : found.getCountry();
    }

    /**
     * The index of the station the stop is part of, or -1 without one, with a warning if the stop's feed is loaded: then
     * the stop has another ID now.
     */
    private int indexOf(TimetableStore store, RailNetwork network, String stopId) {
        int station = store.stations().indexOf(network.stationOf(stopId)).orElse(-1);
        if (station < 0 && network.loadedSources().contains(StopIds.source(stopId))) {
            log.warn("The change time for {} matched no station", stopId);
        }
        return station;
    }
}
