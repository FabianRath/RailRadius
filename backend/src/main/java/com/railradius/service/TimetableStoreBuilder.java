package com.railradius.service;

import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;
import java.util.stream.IntStream;

/** Lays out {@link MergedTrips} as the arrays of a {@link TimetableStore}. */
final class TimetableStoreBuilder {

    private static final String LINE_SEPARATOR = " / ";
    // What some feeds have in place of a line: its number ("91N", "145-W") or the train's ("Os 5015", "367 HARGITA")
    private static final Pattern NO_LINE =
            Pattern.compile("\\d+(?:-?\\p{L})?|\\d{3,} .*|\\p{L}+(?:-\\p{L})? \\d{3,}.*");
    private static final Pattern DIGIT = Pattern.compile("\\d");

    private static final int BITS_PER_WORD = Long.SIZE;
    private static final int SECONDS_SHIFT = Integer.SIZE;
    private static final long EVENT_MASK = 0xFFFF_FFFFL;

    /** What a store is built of; {@link PastDays} cuts it before the store derives anything from it. */
    record LaidOut(TimetableStore.Parts parts, long[] regularDeparture) {}

    private record Events(int[] tripFirstEvent, int[] station, int[] depSec, int[] arrSec) {}

    record Departures(int[] start, int[] seconds, int[] events) {}

    private TimetableStoreBuilder() {
    }

    /** The store of all the trips' days, past ones too. */
    static TimetableStore build(MergedTrips merged) {
        LaidOut laidOut = laidOut(merged);
        return TimetableStore.of(laidOut.parts(), laidOut.regularDeparture());
    }

    static LaidOut laidOut(MergedTrips merged) {
        TimetableStore.Parts parts = parts(merged);
        int[] minRunningDays = merged.trips().stream().mapToInt(MergedTrips.Trip::minRunningDays).toArray();
        return new LaidOut(parts, regularDepartures(parts, eventTrips(parts.tripFirstEvent()), minRunningDays));
    }

    private static TimetableStore.Parts parts(MergedTrips merged) {
        List<MergedTrips.Trip> trips = merged.trips();
        Events events = events(merged);
        DayPatterns.Builder dayPatterns = new DayPatterns.Builder();
        int[] tripDayPattern = trips.stream().mapToInt(trip -> dayPatterns.intern(trip.days())).toArray();
        byte[] tripQuality = new byte[trips.size()];
        for (int trip = 0; trip < tripQuality.length; trip++) {
            tripQuality[trip] = trips.get(trip).quality().bits(trips.get(trip).isTheoretical());
        }
        StringTable routeNames = new StringTable();
        int[] tripRouteName = trips.stream().mapToInt(trip -> routeNames.index(line(trip))).toArray();
        PackedStrings tripIds = PackedStrings.of(trips.stream().map(MergedTrips.Trip::tripId).toList());
        Departures departures = departures(merged.stationIds().size(), events.station(), events.depSec());
        StationTable stations = StationTable.of(merged.stationIds());
        return new TimetableStore.Parts(stations, events.tripFirstEvent(), events.station(), events.depSec(),
                events.arrSec(),
                access(trips, events.tripFirstEvent()),
                dayPatterns.build(), tripDayPattern, tripQuality,
                routeNames.packed(), tripRouteName, tripIds, departures.start(),
                departures.seconds(), departures.events());
    }

    private static Events events(MergedTrips merged) {
        List<MergedTrips.Trip> trips = merged.trips();
        int[] tripFirstEvent = new int[trips.size() + 1];
        for (int trip = 0; trip < trips.size(); trip++) {
            tripFirstEvent[trip + 1] = tripFirstEvent[trip] + trips.get(trip).stopCount();
        }
        int eventCount = tripFirstEvent[trips.size()];
        int[] station = new int[eventCount];
        int[] depSec = new int[eventCount];
        int[] arrSec = new int[eventCount];
        IntStream.range(0, trips.size()).parallel().forEach(trip -> {
            MergedTrips.Trip stops = trips.get(trip);
            int first = tripFirstEvent[trip];
            stops.columns().copyTimes(stops.index(), depSec, arrSec, first);
            for (int stop = 0; stop < stops.stopCount(); stop++) {
                station[first + stop] = merged.stationIndexes()[stops.station(stop)];
            }
        });
        return new Events(tripFirstEvent, station, depSec, arrSec);
    }

    /** The trip's line, null without one. A joined train's names are {@link #lineOf}. */
    private static String line(MergedTrips.Trip trip) {
        if (!trip.columns().hasSeveralLines(trip.index())) return trip.routeName();
        List<String> names = trip.columns().lines(trip.index());
        return names.isEmpty() ? null : lineOf(names);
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
    static Departures departures(int stationCount, int[] evStation, int[] evDepSec) {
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
        IntStream.range(0, stationCount).parallel()
                .forEach(station -> Arrays.sort(keys, start[station], start[station + 1]));
        for (int position = 0; position < keys.length; position++) {
            seconds[position] = (int) (keys[position] >>> SECONDS_SHIFT);
            departureEvents[position] = (int) (keys[position] & EVENT_MASK);
        }
        return new Departures(start, seconds, departureEvents);
    }

    /** Where passengers may not board or not leave, the trips' events one after the other. */
    private static EventAccess access(List<MergedTrips.Trip> trips, int[] tripFirstEvent) {
        EventAccess access = EventAccess.allOpen(tripFirstEvent[trips.size()]);
        for (int trip = 0; trip < trips.size(); trip++) {
            for (int stop = 0; stop < trips.get(trip).stopCount(); stop++) {
                byte stopAccess = trips.get(trip).access(stop);
                access.set(tripFirstEvent[trip] + stop, !StopAccess.mayBoard(stopAccess),
                        !StopAccess.mayAlight(stopAccess));
            }
        }
        return access;
    }

    private static int[] eventTrips(int[] tripFirstEvent) {
        int[] trips = new int[tripFirstEvent[tripFirstEvent.length - 1]];
        for (int trip = 0; trip + 1 < tripFirstEvent.length; trip++) {
            Arrays.fill(trips, tripFirstEvent[trip], tripFirstEvent[trip + 1], trip);
        }
        return trips;
    }

    /**
     * Per event: whether all trips leaving its station at its time together run on enough days for its trip's feed
     * ({@link RareTrainFilter#runsOftenEnough}). A variant can match its regular train at the first stop and leave a
     * later one at another time on a few days only (B33: Snälltåget NT from Berlin at 21:07 on 4 days, the regular
     * ones at 20:53, 21:06 and 21:09); a ride must not continue from such a stop. Equal times are next to each other
     * in a station's departures, so each such group is checked once.
     */
    private static long[] regularDepartures(TimetableStore.Parts parts, int[] evTrip, int[] minRunningDays) {
        int[] depStart = parts.depStart();
        int[] depSec = parts.depSec();
        int[] depEvent = parts.depEvent();
        boolean[] regularAt = new boolean[depEvent.length];
        IntStream.range(0, parts.stations().size()).parallel().forEach(station -> {
            int groupStart = depStart[station];
            while (groupStart < depStart[station + 1]) {
                int groupEnd = groupStart;
                ServiceDays days = null;
                for (; groupEnd < depStart[station + 1] && depSec[groupEnd] == depSec[groupStart]; groupEnd++) {
                    ServiceDays twinDays = parts.dayPatterns().days(parts.tripDayPattern()[evTrip[depEvent[groupEnd]]]);
                    days = days == null ? twinDays : days.union(twinDays);
                }
                for (int position = groupStart; position < groupEnd; position++) {
                    regularAt[position] =
                            RareTrainFilter.runsOftenEnough(days, minRunningDays[evTrip[depEvent[position]]]);
                }
                groupStart = groupEnd;
            }
        });
        long[] regular = new long[(evTrip.length + BITS_PER_WORD - 1) / BITS_PER_WORD];
        for (int position = 0; position < depEvent.length; position++) {
            if (regularAt[position]) regular[depEvent[position] / BITS_PER_WORD] |= 1L << depEvent[position];
        }
        return regular;
    }
}
