package com.railradius.service;

import com.railradius.model.Station;
import com.railradius.util.Coordinates;
import com.railradius.util.GtfsTime;
import com.railradius.util.StopIds;

import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.BitSet;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.stream.IntStream;

/**
 * What a store file says about the coming 4 weeks, as {@link KnownFactsCheck} asks it: live trains only, and only
 * rides the search would take. Days are bits of an int, bit 0 is today.
 */
final class StoreFacts {

    static final int DAYS = SearchHorizon.FOUR_WEEKS_DAYS;
    static final int DAYS_PER_WEEK = 7;
    static final int WEEKS = DAYS / DAYS_PER_WEEK;
    private static final double GRID_CELL_DEG = 0.02;
    private static final int EVERY_DAY = (1 << DAYS) - 1;
    private static final int WHOLE_WEEK = (1 << DAYS_PER_WEEK) - 1;
    private static final int MAX_CUT_PAUSE_MINUTES = 45;
    private static final int MAX_CUTS = 2;
    // Summer time then, if the zone has it
    private static final int HALF_A_YEAR_DAYS = 182;

    /** Direct trains between two places: how many leave on each day, and the fastest one's minutes. */
    record DirectTrains(int[] perDay, int fastestMinutes) {
        boolean any() {
            return fastestMinutes != Integer.MAX_VALUE;
        }
    }

    /** Trains that together make the ride, each starting where the one before ends; number is null if they differ. */
    record CutTrain(List<String> cutAt, String number, int minutes) {}

    /** A ride so far: up to the last stop of its last trip. */
    private record Part(int trip, int minutes, int days, List<String> cutAt, boolean sameNumber) {}

    private final int todayEpochDay;
    private final TimetableStore store;
    private final TripInfos tripInfos;
    private final Map<String, FeedTimespan> feeds = new HashMap<>();
    private final Station[] stations;
    private final PointGrid<Integer> grid;
    private final int[] tripDays;
    private final int[] stationDays;

    StoreFacts(BinaryCacheStore.BinaryCacheData data, LocalDate today) {
        todayEpochDay = Math.toIntExact(today.toEpochDay());
        store = data.store();
        tripInfos = data.tripInfos();
        data.feeds().forEach(feed -> feeds.put(feed.source(), feed));
        stations = new Station[store.stations().size()];
        for (Station station : data.stations()) {
            store.stations().indexOf(station.getId()).ifPresent(index -> stations[index] = station);
        }
        grid = new PointGrid<>(IntStream.range(0, stations.length).boxed()
                .filter(index -> stations[index] != null && stations[index].hasCoordinates()).toList(),
                GRID_CELL_DEG, index -> stations[index].getLatitude(), index -> stations[index].getLongitude());
        int[] patternDays = IntStream.range(0, store.dayPatterns().size())
                .map(pattern -> bits(store.dayPatterns().days(pattern), todayEpochDay)).toArray();
        tripDays = IntStream.range(0, store.tripCount())
                .map(trip -> store.ridesIn(NetworkMode.LIVE, trip) ? patternDays[store.dayPattern(trip)] : 0).toArray();
        stationDays = new int[stations.length];
        for (int trip = 0; trip < store.tripCount(); trip++) {
            for (int event = store.firstEvent(trip); event < store.endEvent(trip); event++) {
                stationDays[store.station(event)] |= tripDays[trip];
            }
        }
    }

    private static int bits(ServiceDays days, int today) {
        if (days == ServiceDays.EVERY_DAY) return EVERY_DAY;
        return days.from(today).before(today + DAYS).epochDays().map(day -> 1 << (day - today))
                .reduce(0, (a, b) -> a | b);
    }

    StationTrains stationTrains() {
        return new StationTrains(store, stations, tripDays);
    }

    /** The stations around the place, nearest first, also those without live trains. */
    List<Integer> stationsAt(KnownFacts.Place place, double radiusMeters) {
        return grid.near(place.latitude(), place.longitude()).stream()
                .filter(index -> meters(place, index) <= radiusMeters)
                .sorted(Comparator.comparingDouble(index -> meters(place, index))).toList();
    }

    List<Integer> stationsAt(KnownFacts.Place place) {
        return stationsAt(place, place.radiusMeters());
    }

    private double meters(KnownFacts.Place place, int station) {
        return Coordinates.distanceMeters(place.latitude(), place.longitude(), stations[station].getLatitude(),
                stations[station].getLongitude());
    }

    boolean hasTrains(int station) {
        return stationDays[station] != 0;
    }

    String name(int station) {
        return stations[station].getName();
    }

    /** The feed the station's ID comes from. */
    Optional<FeedTimespan> feedOf(int station) {
        String id = store.stations().id(station);
        return Optional.ofNullable(feeds.get(StopIds.source(id)));
    }

    List<Integer> stationsNamed(String name) {
        return IntStream.range(0, stations.length).filter(this::hasTrains)
                .filter(index -> stations[index] != null && name.equalsIgnoreCase(name(index))).boxed().toList();
    }

    /** Those that leave and arrive within the windows, by the clocks of the two places. */
    DirectTrains directTrains(Collection<Integer> from, Collection<Integer> to, KnownFacts.ClockWindow leaves,
                              KnownFacts.ClockWindow arrives) {
        Set<Integer> targets = new HashSet<>(to);
        // By the minute they leave, so a train that two feeds publish counts once
        Map<Integer, Integer> daysByDeparture = new HashMap<>();
        int fastest = Integer.MAX_VALUE;
        for (int board : boardings(from)) {
            int minutes = minutesTo(targets, board);
            if (minutes < 0) continue;
            int departureSeconds = store.departureSeconds(board);
            int trip = store.tripOf(board);
            if (!leaves.contains(localMinute(store.station(board), trip, departureSeconds))) continue;
            int arrivalSeconds = departureSeconds + minutes * GtfsTime.SECONDS_PER_MINUTE;
            if (!arrives.contains(localMinute(to.iterator().next(), trip, arrivalSeconds))) continue;
            fastest = Math.min(fastest, minutes);
            daysByDeparture.merge(GtfsTime.minuteOfDay(departureSeconds), tripDays[trip], (a, b) -> a | b);
        }
        int[] perDay = new int[DAYS];
        for (int days : daysByDeparture.values()) {
            for (int day = 0; day < DAYS; day++) perDay[day] += days >>> day & 1;
        }
        return new DirectTrains(perDay, fastest);
    }

    /** The minute of the day that the station's clocks show then, on the trip's first day of the 4 weeks. */
    private int localMinute(int station, int trip, int referenceSeconds) {
        int epochDay = todayEpochDay + Integer.numberOfTrailingZeros(tripDays[trip]);
        int seconds = LocalTimes.localSeconds(stations[station].getTimeZone(), referenceSeconds, epochDay);
        return GtfsTime.minuteOfDay(Math.floorMod(seconds, GtfsTime.SECONDS_PER_DAY));
    }

    /** Where a train of the 4 weeks may be boarded. */
    private int[] boardings(Collection<Integer> from) {
        return from.stream().flatMapToInt(station -> IntStream.range(store.departuresStart(station),
                        store.departuresEnd(station)).map(store::departureEventAt))
                .filter(event -> tripDays[store.tripOf(event)] != 0 && store.isRegularDeparture(event)
                        && store.access().mayBoard(event)).toArray();
    }

    /** Minutes of the ride from the event to its trip's first stop at a target; -1 if it has none. */
    private int minutesTo(Set<Integer> targets, int board) {
        int minutes = 0;
        int end = store.endEvent(store.tripOf(board));
        for (int event = board; event + 1 < end && store.hasLeg(event); event++) {
            minutes += store.rideLegMinutes(board, event);
            if (targets.contains(store.station(event + 1)) && store.access().mayAlight(event + 1)) return minutes;
        }
        return -1;
    }

    int directStationCount(Collection<Integer> from) {
        BitSet reached = new BitSet();
        for (int board : boardings(from)) {
            int end = store.endEvent(store.tripOf(board));
            for (int event = board; event + 1 < end && store.hasLeg(event); event++) {
                if (store.access().mayAlight(event + 1)) reached.set(store.station(event + 1));
            }
        }
        from.forEach(reached::clear);
        return reached.cardinality();
    }

    /**
     * The fastest way from from to to on trains that each start where the one before has ended, up to
     * {@link #MAX_CUT_PAUSE_MINUTES} later: what is left of a direct train that its feeds publish in parts. Of those
     * that take at most maxMinutes, parts of one number come before others.
     */
    Optional<CutTrain> cutTrain(Collection<Integer> from, Collection<Integer> to, double maxMinutes) {
        Set<Integer> targets = new HashSet<>(to);
        List<CutTrain> found = new ArrayList<>();
        List<Part> parts = new ArrayList<>();
        for (int board : boardings(from)) {
            int trip = store.tripOf(board);
            if (minutesTo(targets, board) >= 0) continue;
            int minutes = minutesTo(Set.of(store.station(store.endEvent(trip) - 1)), board);
            if (minutes >= 0) parts.add(new Part(trip, minutes, tripDays[trip], List.of(), true));
        }
        for (int cut = 0; cut < MAX_CUTS; cut++) {
            List<Part> longer = new ArrayList<>();
            for (Part part : parts) addNext(part, targets, longer, found);
            parts = longer;
        }
        return found.stream().filter(train -> train.minutes() <= maxMinutes)
                .min(Comparator.comparing((CutTrain train) -> train.number() == null)
                .thenComparingInt(CutTrain::minutes));
    }

    private void addNext(Part part, Set<Integer> targets, List<Part> longer, List<CutTrain> found) {
        int last = store.endEvent(part.trip()) - 1;
        int station = store.station(last);
        String number = number(part.trip());
        for (int board : boardings(List.of(station))) {
            int trip = store.tripOf(board);
            int pause = Math.floorMod(GtfsTime.minuteOfDay(store.departureSeconds(board))
                    - GtfsTime.minuteOfDay(store.arrivalSeconds(last)), GtfsTime.MINUTES_PER_DAY);
            // The next part may count its days from the day after
            int days = part.days() & (tripDays[trip] | tripDays[trip] >>> 1 | tripDays[trip] << 1);
            if (board != store.firstEvent(trip) || pause > MAX_CUT_PAUSE_MINUTES || days == 0) continue;
            boolean sameNumber = part.sameNumber() && number != null && number.equals(number(trip));
            List<String> cutAt = new ArrayList<>(part.cutAt());
            cutAt.add(name(station));
            int minutes = minutesTo(targets, board);
            if (minutes >= 0) {
                found.add(new CutTrain(cutAt, sameNumber ? number : null, part.minutes() + pause + minutes));
            } else if (sameNumber) {
                int whole = minutesTo(Set.of(store.station(store.endEvent(trip) - 1)), board);
                if (whole >= 0) longer.add(new Part(trip, part.minutes() + pause + whole, days, cutAt, true));
            }
        }
    }

    /** The trip's train number without its category, null if the feed has none. */
    private String number(int trip) {
        String number = tripInfos.get(trip).trainNumber();
        if (number == null) return null;
        String digits = number.replaceAll("\\D", "").replaceFirst("^0+", "");
        return digits.isEmpty() ? null : digits;
    }

    /** The country's stations with trains whose clocks differ from the zone's, now or in half a year. */
    List<Integer> stationsOffClock(String country, ZoneId zone) {
        return IntStream.range(0, stations.length).filter(this::hasTrains)
                .filter(station -> isIn(station, country))
                .filter(station -> IntStream.of(todayEpochDay, todayEpochDay + HALF_A_YEAR_DAYS).anyMatch(day ->
                        LocalTimes.localSeconds(stations[station].getTimeZone(), 0, day)
                                != LocalTimes.localSeconds(zone.getId(), 0, day)))
                .boxed().toList();
    }

    private boolean isIn(int station, String country) {
        return stations[station] != null && country.equals(stations[station].getCountry());
    }

    /** The country's stations with a train in each week. */
    int[] stationsPerWeek(String country) {
        int[] perWeek = new int[WEEKS];
        for (int station = 0; station < stations.length; station++) {
            if (!isIn(station, country)) continue;
            for (int week = 0; week < perWeek.length; week++) {
                if ((stationDays[station] >>> week * DAYS_PER_WEEK & WHOLE_WEEK) != 0) perWeek[week]++;
            }
        }
        return perWeek;
    }

    /** The trains that stop in the country on each day. */
    int[] trainsPerDay(String country) {
        int[] perDay = new int[DAYS];
        for (int trip = 0; trip < tripDays.length; trip++) {
            if (tripDays[trip] == 0) continue;
            boolean stops = IntStream.range(store.firstEvent(trip), store.endEvent(trip))
                    .anyMatch(event -> isIn(store.station(event), country));
            for (int day = 0; stops && day < DAYS; day++) perDay[day] += tripDays[trip] >>> day & 1;
        }
        return perDay;
    }

    /** The middle one of the week's seven daily values, so a holiday does not count. */
    static int medianOfWeek(int[] perDay, int week) {
        int[] days = Arrays.copyOfRange(perDay, week * DAYS_PER_WEEK, (week + 1) * DAYS_PER_WEEK);
        Arrays.sort(days);
        return days[DAYS_PER_WEEK / 2];
    }
}
