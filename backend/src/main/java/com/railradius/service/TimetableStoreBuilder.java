package com.railradius.service;

import com.railradius.model.Connection;

import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.regex.Pattern;

/** Lays out {@link MergedTrips} as the arrays of a {@link TimetableStore}. */
final class TimetableStoreBuilder {

    private static final String LINE_SEPARATOR = " / ";
    // What some feeds have in place of a line: its number ("91N", "145-W") or the train's ("Os 5015", "367 HARGITA")
    private static final Pattern NO_LINE =
            Pattern.compile("\\d+(?:-?\\p{L})?|\\d{3,} .*|\\p{L}+(?:-\\p{L})? \\d{3,}.*");
    private static final Pattern DIGIT = Pattern.compile("\\d");

    private static final int SECONDS_SHIFT = Integer.SIZE;
    private static final long EVENT_MASK = 0xFFFF_FFFFL;

    /** Everything a TimetableStore holds except what it derives itself; tripQuality as {@link DataQuality#bits}. */
    record Parts(StationTable stations, int[] tripFirstEvent, int[] evStation, int[] evDepSec, int[] evArrSec,
                 EventAccess access, DayPatterns dayPatterns, int[] tripDayPattern, byte[] tripQuality,
                 PackedStrings routeNames, int[] tripRouteName, PackedStrings tripIds, int[] depStart, int[] depSec,
                 int[] depEvent) {}

    private record Events(int[] tripFirstEvent, int[] station, int[] depSec, int[] arrSec) {}

    private record Departures(int[] start, int[] seconds, int[] events) {}

    private TimetableStoreBuilder() {
    }

    static Parts parts(MergedTrips merged) {
        List<MergedTrips.Trip> trips = merged.trips();
        Events events = events(trips);
        DayPatterns.Builder dayPatterns = new DayPatterns.Builder();
        int[] tripDayPattern = trips.stream().mapToInt(trip -> dayPatterns.intern(trip.days())).toArray();
        byte[] tripQuality = new byte[trips.size()];
        for (int trip = 0; trip < tripQuality.length; trip++) {
            tripQuality[trip] = trips.get(trip).quality().bits(trips.get(trip).theoretical());
        }
        Map<String, Integer> routeNameIndexes = new HashMap<>();
        int[] tripRouteName = trips.stream().mapToInt(trip -> routeNameIndex(trip, routeNameIndexes)).toArray();
        PackedStrings tripIds = PackedStrings.of(trips.stream().map(MergedTrips.Trip::tripId).toList());
        Departures departures = departures(merged.stationIndexes().size(), events.station(), events.depSec());
        StationTable stations = StationTable.of(inIndexOrder(merged.stationIndexes()));
        return new Parts(stations, events.tripFirstEvent(), events.station(), events.depSec(), events.arrSec(),
                EventAccess.of(trips, events.tripFirstEvent()),
                dayPatterns.build(), tripDayPattern, tripQuality,
                PackedStrings.of(inIndexOrder(routeNameIndexes)), tripRouteName, tripIds, departures.start(),
                departures.seconds(), departures.events());
    }

    /**
     * The parts of a store that can search but has no route names or trip IDs (the browser's, {@link BrowserDataFile}):
     * the departures are derived from the events.
     */
    static Parts withoutTripNames(StationTable stations, int[] tripFirstEvent, int[] evStation, int[] evDepSec,
                                  int[] evArrSec, EventAccess access, DayPatterns dayPatterns, int[] tripDayPattern,
                                  byte[] tripQuality) {
        int[] tripRouteName = new int[tripDayPattern.length];
        Arrays.fill(tripRouteName, TimetableStore.NO_ROUTE_NAME);
        return withDerivedDepartures(stations, tripFirstEvent, evStation, evDepSec, evArrSec, access, dayPatterns,
                tripDayPattern, tripQuality, PackedStrings.of(List.of()), tripRouteName, PackedStrings.of(List.of()));
    }

    /** The parts of these trips, with the departures derived from their events. */
    static Parts withDerivedDepartures(StationTable stations, int[] tripFirstEvent, int[] evStation, int[] evDepSec,
                                       int[] evArrSec, EventAccess access, DayPatterns dayPatterns,
                                       int[] tripDayPattern,
                                       byte[] tripQuality, PackedStrings routeNames, int[] tripRouteName,
                                       PackedStrings tripIds) {
        Departures departures = departures(stations.size(), evStation, evDepSec);
        return new Parts(stations, tripFirstEvent, evStation, evDepSec, evArrSec, access, dayPatterns, tripDayPattern,
                tripQuality, routeNames, tripRouteName, tripIds, departures.start(), departures.seconds(), departures.events());
    }

    private static Events events(List<MergedTrips.Trip> trips) {
        int[] tripFirstEvent = new int[trips.size() + 1];
        for (int trip = 0; trip < trips.size(); trip++) {
            tripFirstEvent[trip + 1] = tripFirstEvent[trip] + trips.get(trip).stops().size();
        }
        int eventCount = tripFirstEvent[trips.size()];
        int[] station = new int[eventCount];
        int[] depSec = new int[eventCount];
        int[] arrSec = new int[eventCount];
        Arrays.fill(depSec, TimetableStore.NO_LEG);
        Arrays.fill(arrSec, TimetableStore.NO_LEG);
        for (int trip = 0; trip < trips.size(); trip++) {
            MergedTrips.Trip merged = trips.get(trip);
            int first = tripFirstEvent[trip];
            System.arraycopy(merged.stationIndexes(), 0, station, first, merged.stationIndexes().length);
            Connection[] legs = merged.legConnections();
            for (int leg = 0; leg < legs.length; leg++) {
                if (legs[leg] == null) continue;
                depSec[first + leg] = legs[leg].getDepartureTimeSeconds();
                arrSec[first + leg + 1] = legs[leg].getArrivalTimeSeconds();
            }
        }
        return new Events(tripFirstEvent, station, depSec, arrSec);
    }

    /** The trip's line: every connection carries its route's name. A joined train's names are {@link #lineOf}. */
    private static int routeNameIndex(MergedTrips.Trip trip, Map<String, Integer> routeNameIndexes) {
        List<String> names = Arrays.stream(trip.legConnections()).filter(Objects::nonNull)
                .map(Connection::getRouteName).filter(Objects::nonNull).distinct().toList();
        if (names.isEmpty()) return TimetableStore.NO_ROUTE_NAME;
        return routeNameIndexes.computeIfAbsent(lineOf(names), name -> routeNameIndexes.size());
    }

    /**
     * The lines of a train joined from parts of several ({@link ThroughTrains}), "S2 / REX7", once each however its
     * feeds write it ("S 2", "RE" beside "RE11"), without the numbers some feeds have in their place.
     */
    static String lineOf(List<String> names) {
        List<String> lines = names.stream().filter(name -> !NO_LINE.matcher(name).matches()).toList();
        Map<String, String> bySpelling = new LinkedHashMap<>();
        for (String line : lines.isEmpty() ? names.subList(0, 1) : lines) {
            String spelling = line.replace(" ", "");
            boolean lessExact = !DIGIT.matcher(spelling).find() && names.stream().map(name -> name.replace(" ", ""))
                    .anyMatch(other -> other.matches(Pattern.quote(spelling) + "\\d+"));
            if (!lessExact) bySpelling.putIfAbsent(spelling, line);
        }
        return String.join(LINE_SEPARATOR, bySpelling.values());
    }

    /** Each station's events with a leg, by departure time, equal times in event order. */
    private static Departures departures(int stationCount, int[] evStation, int[] evDepSec) {
        int[] start = new int[stationCount + 1];
        for (int event = 0; event < evStation.length; event++) {
            if (evDepSec[event] != TimetableStore.NO_LEG) start[evStation[event] + 1]++;
        }
        Arrays.parallelPrefix(start, Integer::sum);
        // Seconds in the high half, the event in the low half: sorting the keys sorts by time, then by event
        long[] keys = new long[start[stationCount]];
        int[] next = start.clone();
        for (int event = 0; event < evStation.length; event++) {
            int seconds = evDepSec[event];
            if (seconds == TimetableStore.NO_LEG) continue;
            keys[next[evStation[event]]++] = (long) seconds << SECONDS_SHIFT | event;
        }
        int[] seconds = new int[keys.length];
        int[] departureEvents = new int[keys.length];
        for (int station = 0; station < stationCount; station++) {
            Arrays.sort(keys, start[station], start[station + 1]);
        }
        for (int position = 0; position < keys.length; position++) {
            seconds[position] = (int) (keys[position] >>> SECONDS_SHIFT);
            departureEvents[position] = (int) (keys[position] & EVENT_MASK);
        }
        return new Departures(start, seconds, departureEvents);
    }

    private static List<String> inIndexOrder(Map<String, Integer> indexes) {
        String[] byIndex = new String[indexes.size()];
        indexes.forEach((name, index) -> byIndex[index] = name);
        return List.of(byIndex);
    }
}
