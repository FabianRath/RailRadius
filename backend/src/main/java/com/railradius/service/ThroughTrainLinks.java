package com.railradius.service;

import com.railradius.model.Connection;
import com.railradius.model.Station;
import com.railradius.service.MergedTrips.Trip;
import com.railradius.util.Coordinates;
import com.railradius.util.GtfsTime;
import com.railradius.util.StopIds;
import lombok.extern.slf4j.Slf4j;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import java.util.stream.Stream;

/**
 * Finds the trips that run on as another ({@link ThroughTrains}). One does where
 * <ul>
 * <li>its feed says so ({@link SeatTransfers}), or
 * <li>the other has the same train number ({@link TrainNumber}) and leaves the station it ends at within
 * {@link #MAX_STOP_MINUTES}, or
 * <li>the other has the same number, starts at a station on its way and passes its last one, at the same times: two
 * feeds that each have a part of the train, overlapping around the border.
 * </ul>
 * A number joins only trips of the feeds whose numbers name a train ({@link TrainNumberFeeds}), and in some countries
 * parts of one line only where the feed gives them one block. A trip does not run on as one that mostly goes back the
 * way it came, nor, under another number, as one that brings it back near its start. Nor does it by number where two
 * trains with that number leave (or arrive) at different times on the day: the number is then a line's; or where
 * another train of that number passes: the parts are then its connections.
 */
@Slf4j
final class ThroughTrainLinks {

    static final int MAX_STOP_MINUTES = 45;
    // Feeds differ by a minute or two in the times of a train they share
    private static final int SAME_TIME_MINUTES = 2;
    // A line's trains leave further apart than two feeds' times of one train (up to 9 min, at Salzburg)
    private static final int SAME_TRAIN_MINUTES = 10;
    // Of the shorter part's stations, how many the other part may pass too: a train may reverse and pass a few again
    private static final double MAX_SHARED_STATIONS = 1.0 / 3;
    // Of its way over the cut, how far a train at least gets from its start: one that turns round is another train. By
    // number a real one gets as little as 0.39 (Praha-Kladno-Kralupy), Melbourne's trains that turn round up to 0.42
    private static final double MIN_WAY_FORWARD = 0.35;
    private static final double MIN_WAY_FORWARD_IN_SEAT = 0.45;
    private static final TrainNumberFeeds NUMBER_FEEDS = new TrainNumberFeeds();

    /** A trip pair the feed joins, with the days of the feed's own two trips: a merged trip may run on more. */
    record SeatPair(Trip from, ServiceDays fromDays, Trip to, ServiceDays toDays) {}

    /**
     * Trip {@code from} runs on as {@code to} on {@code days} (from's days): its first {@code keptStops} stops, then
     * to's from stop {@code joinStop}, which is the same station, on.
     */
    record Link(int from, int to, int keptStops, int joinStop, int dayShift, ServiceDays days, String rule) {

        private Link on(ServiceDays newDays) {
            return new Link(from, to, keptStops, joinStop, dayShift, newDays, rule);
        }
    }

    private record NumberAt(String number, int station) {}

    /** One train as passengers see it: its number, where it was cut, and when it arrives and leaves there. */
    private record Cut(String number, int station, int arrivalSeconds, int departureSeconds) {}

    private final RailNetwork network;
    private final List<Trip> trips;
    private final String[] numbers;

    private ThroughTrainLinks(List<Trip> trips, RailNetwork network) {
        this.network = network;
        this.trips = trips;
        this.numbers = trips.stream().map(trip -> numberOf(trip, network)).toArray(String[]::new);
    }

    /** Every link between two of the trips, once, with the trips as their places in the list. */
    static List<Link> find(List<Trip> trips, List<SeatPair> seatPairs, RailNetwork network) {
        ThroughTrainLinks finder = new ThroughTrainLinks(trips, network);
        List<Link> links = new ArrayList<>();
        links.addAll(finder.bySeatPairs(seatPairs));
        links.addAll(finder.byNumber());
        links.addAll(finder.byOverlap());
        List<Link> found = merged(links);
        List<Link> kept = finder.withoutRare(found);
        log.info("Through trains: {} links between trips of cut trains {}, {} dropped as rare", kept.size(),
                kept.stream().collect(Collectors.groupingBy(Link::rule, TreeMap::new, Collectors.counting())),
                found.size() - kept.size());
        return kept;
    }

    /** The trip's bare train number, null if it has none. */
    static String numberOf(Trip trip, RailNetwork network) {
        if (trip.legConnections().length == 0) return null;
        return TrainNumber.of(network.tripInfo(trip.tripId()), routeName(trip)).orElse(null);
    }

    /** The trip's bare train number if it can join the trip to another, else null. */
    static String joiningNumber(Trip trip, RailNetwork network) {
        return namesTrains(trip) ? numberOf(trip, network) : null;
    }

    private static boolean namesTrains(Trip trip) {
        return NUMBER_FEEDS.contains(StopIds.source(trip.tripId()));
    }

    /** Links that several rules found, once, on the days of all of them. */
    private static List<Link> merged(List<Link> links) {
        Map<Link, Link> byPlace = new LinkedHashMap<>();
        for (Link link : links) {
            Link place = new Link(link.from(), link.to(), link.keptStops(), link.joinStop(), link.dayShift(),
                    null, null);
            byPlace.merge(place, link, (known, same) -> known.on(known.days().union(same.days())));
        }
        return List.copyOf(byPlace.values());
    }

    private List<Link> bySeatPairs(List<SeatPair> seatPairs) {
        Map<Trip, Integer> indexes = new IdentityHashMap<>();
        for (int i = 0; i < trips.size(); i++) indexes.put(trips.get(i), i);
        List<Link> links = new ArrayList<>();
        for (SeatPair pair : seatPairs) {
            int from = indexes.get(pair.from());
            int to = indexes.get(pair.to());
            boolean sameTrain = numbers[from] != null && numbers[from].equals(numbers[to]);
            if (!sameTrain && turnsRound(pair.from(), pair.to(), MIN_WAY_FORWARD_IN_SEAT)) continue;
            endToStart(from, pair.fromDays(), to, pair.toDays(), "seat").ifPresent(links::add);
        }
        return links;
    }

    /** Pairs of the same number that end and start at one station, on the days where no other could be meant. */
    private List<Link> byNumber() {
        Map<NumberAt, List<Integer>> ending = new HashMap<>();
        Map<NumberAt, List<Integer>> starting = new HashMap<>();
        for (int i = 0; i < trips.size(); i++) {
            if (!joinsByNumber(i)) continue;
            int[] stations = trips.get(i).stationIndexes();
            ending.computeIfAbsent(new NumberAt(numbers[i], stations[stations.length - 1]), k -> new ArrayList<>())
                    .add(i);
            starting.computeIfAbsent(new NumberAt(numbers[i], stations[0]), k -> new ArrayList<>()).add(i);
        }
        ending.keySet().retainAll(starting.keySet());
        Map<NumberAt, List<Integer>> passing = passing(ending.keySet());
        List<Link> links = new ArrayList<>();
        ending.forEach((at, from) -> {
            List<Link> here = new ArrayList<>();
            for (int first : from) {
                for (int second : starting.getOrDefault(at, List.of())) {
                    if (first == second || turnsRound(trips.get(first), trips.get(second), MIN_WAY_FORWARD)) continue;
                    endToStart(first, trips.get(first).days(), second, trips.get(second).days(), "number")
                            .ifPresent(here::add);
                }
            }
            for (Link link : here) {
                Trip first = trips.get(link.from());
                Trip second = trips.get(link.to());
                if (lacksBlock(first, second) || mayEndForAChange(first, second)) continue;
                ServiceDays clear = link.days();
                for (Link other : here) {
                    if (contradicts(link, other)) clear = clear.minus(other.days());
                }
                for (int whole : passing.getOrDefault(at, List.of())) {
                    if (isAnotherTrain(whole, link)) clear = clear.minus(trips.get(whole).days());
                }
                if (!clear.isEmpty()) links.add(link.on(clear));
            }
        });
        return links;
    }

    /** The trips of a number that call at one of these places on their way, by the place. */
    private Map<NumberAt, List<Integer>> passing(Set<NumberAt> places) {
        Map<NumberAt, List<Integer>> passing = new HashMap<>();
        for (int i = 0; i < trips.size(); i++) {
            if (!joinsByNumber(i)) continue;
            int[] stations = trips.get(i).stationIndexes();
            for (int stop = 1; stop < stations.length - 1; stop++) {
                NumberAt at = new NumberAt(numbers[i], stations[stop]);
                if (places.contains(at)) passing.computeIfAbsent(at, k -> new ArrayList<>()).add(i);
            }
        }
        return passing;
    }

    /**
     * Whether the trip passes where the link joins, at that time, and stops nowhere else on the joined train's way:
     * Renfe's 18030 Madrid-Jaén passes Linares-Baeza, and its feed numbers the shuttles that bring passengers there
     * from the two stations it leaves out 18030 too.
     */
    private boolean isAnotherTrain(int trip, Link link) {
        Trip whole = trips.get(trip);
        Trip first = trips.get(link.from());
        Trip second = trips.get(link.to());
        Set<Integer> joined = IntStream.concat(Arrays.stream(first.stationIndexes()),
                Arrays.stream(second.stationIndexes())).boxed().collect(Collectors.toSet());
        int[] stations = whole.stationIndexes();
        int cut = second.stationIndexes()[0];
        boolean passes = false;
        for (int stop = 0; stop < stations.length; stop++) {
            if (stations[stop] != cut) {
                if (joined.contains(stations[stop])) return false;
            } else if (within(SAME_TRAIN_MINUTES, whole.departureSeconds(stop), second.departureSeconds(0))) {
                passes = true;
            }
        }
        return passes;
    }

    private boolean joinsByNumber(int trip) {
        return numbers[trip] != null && namesTrains(trips.get(trip));
    }

    /** Whether the two are of one line inside a country where the number needs the feed's block, and have none. */
    private boolean lacksBlock(Trip first, Trip second) {
        String country = network.getStation(first.stops().getFirst()).getCountry();
        if (!NUMBER_FEEDS.needsBlockIn(country) || !Objects.equals(routeName(first), routeName(second))) return false;
        boolean inside = Stream.of(first, second).flatMap(trip -> trip.stops().stream())
                .allMatch(stop -> country.equals(network.getStation(stop).getCountry()));
        String block = network.block(first.tripId());
        return inside && (block == null || !block.equals(network.block(second.tripId())));
    }

    /**
     * Whether a railway's line that leaves such a country may end here for a change into a train of its number, as RB23
     * to Świnoujście does at Zinnowitz on some days: the feed names no block for either part. One block or two are no
     * sign of it, as trains get another at some stations (RB6 at Mittenwald).
     */
    private boolean mayEndForAChange(Trip first, Trip second) {
        String source = StopIds.source(first.tripId());
        return NUMBER_FEEDS.needsBlocks(source) && source.equals(StopIds.source(second.tripId()))
                && NUMBER_FEEDS.needsBlockIn(network.getStation(second.stops().getFirst()).getCountry())
                && Objects.equals(routeName(first), routeName(second))
                && Objects.equals(network.tripInfo(first.tripId()).operator(),
                        network.tripInfo(second.tripId()).operator())
                && network.block(first.tripId()) == null && network.block(second.tripId()) == null;
    }

    /** Whether the two would make one train leave, or arrive, at two times. */
    private boolean contradicts(Link link, Link other) {
        return link.from() == other.from()
                && !within(SAME_TRAIN_MINUTES, trips.get(link.to()).departureSeconds(0),
                        trips.get(other.to()).departureSeconds(0))
                || link.to() == other.to()
                && !within(SAME_TRAIN_MINUTES, trips.get(link.from()).lastArrivalSeconds(),
                        trips.get(other.from()).lastArrivalSeconds());
    }

    private Optional<Link> endToStart(int from, ServiceDays fromDays, int to, ServiceDays toDays, String rule) {
        Trip first = trips.get(from);
        Trip second = trips.get(to);
        int arrival = first.lastArrivalSeconds();
        int departure = second.departureSeconds(0);
        int[] stations = first.stationIndexes();
        if (first.theoretical() != second.theoretical() || arrival == TimetableStore.NO_LEG
                || departure == TimetableStore.NO_LEG || stations[stations.length - 1] != second.stationIndexes()[0]) {
            return Optional.empty();
        }
        int dayShift = Math.ceilDiv(arrival - departure, GtfsTime.SECONDS_PER_DAY);
        int stopMinutes = (departure + dayShift * GtfsTime.SECONDS_PER_DAY - arrival) / GtfsTime.SECONDS_PER_MINUTE;
        if (dayShift < 0 || stopMinutes > MAX_STOP_MINUTES || goesBack(first, second)) return Optional.empty();
        ServiceDays days = fromDays.intersect(toDays, dayShift);
        if (days.isEmpty()) return Optional.empty();
        return Optional.of(new Link(from, to, stations.length, 0, dayShift, days, rule));
    }

    /** Pairs of the same number where the second starts on the way of the first and passes its last station. */
    private List<Link> byOverlap() {
        Map<NumberAt, List<Integer>> starting = new HashMap<>();
        for (int i = 0; i < trips.size(); i++) {
            if (!joinsByNumber(i)) continue;
            starting.computeIfAbsent(new NumberAt(numbers[i], trips.get(i).stationIndexes()[0]),
                    k -> new ArrayList<>()).add(i);
        }
        List<Link> links = new ArrayList<>();
        for (int from = 0; from < trips.size(); from++) {
            if (!joinsByNumber(from)) continue;
            int[] stations = trips.get(from).stationIndexes();
            for (int stop = 1; stop < stations.length - 1; stop++) {
                for (int to : starting.getOrDefault(new NumberAt(numbers[from], stations[stop]), List.of())) {
                    overlap(from, stop, to).ifPresent(links::add);
                }
            }
        }
        return links;
    }

    private Optional<Link> overlap(int from, int stop, int to) {
        Trip first = trips.get(from);
        Trip second = trips.get(to);
        int[] stations = first.stationIndexes();
        int[] later = second.stationIndexes();
        int lastArrival = first.lastArrivalSeconds();
        if (first.theoretical() != second.theoretical() || lastArrival == TimetableStore.NO_LEG
                || lacksBlock(first, second)) {
            return Optional.empty();
        }
        int dayShift = Math.floorDiv(first.departureSeconds(stop) + SAME_TIME_MINUTES * GtfsTime.SECONDS_PER_MINUTE
                - second.departureSeconds(0), GtfsTime.SECONDS_PER_DAY);
        int shiftSeconds = dayShift * GtfsTime.SECONDS_PER_DAY;
        if (dayShift < 0 || !within(SAME_TIME_MINUTES, first.departureSeconds(stop),
                second.departureSeconds(0) + shiftSeconds)) {
            return Optional.empty();
        }
        int end = 1;
        while (end < later.length - 1 && later[end] != stations[stations.length - 1]) end++;
        if (end == later.length - 1 || !within(SAME_TIME_MINUTES, lastArrival,
                second.arrivalSeconds(end) + shiftSeconds)) {
            return Optional.empty();
        }
        ServiceDays days = first.days().intersect(second.days(), dayShift);
        if (days.isEmpty()) return Optional.empty();
        // Between the two shared stations, the feed with more stops has the train
        return Optional.of(stations.length - 1 - stop > end
                ? new Link(from, to, stations.length, end, dayShift, days, "overlap")
                : new Link(from, to, stop + 1, 0, dayShift, days, "overlap"));
    }

    private static boolean goesBack(Trip first, Trip second) {
        Set<Integer> before = new HashSet<>();
        for (int i = 0; i < first.stationIndexes().length - 1; i++) before.add(first.stationIndexes()[i]);
        Set<Integer> after = new HashSet<>();
        for (int i = 1; i < second.stationIndexes().length; i++) after.add(second.stationIndexes()[i]);
        long shared = after.stream().filter(before::contains).count();
        return shared > MAX_SHARED_STATIONS * Math.min(before.size(), after.size());
    }

    /** Whether the second trip brings the train back near where the first began, by whatever line. */
    private boolean turnsRound(Trip first, Trip second, double minWayForward) {
        Station start = network.getStation(first.stops().getFirst());
        Station cut = network.getStation(second.stops().getFirst());
        Station end = network.getStation(second.stops().getLast());
        return meters(start, end) < minWayForward * (meters(start, cut) + meters(cut, end));
    }

    private static double meters(Station from, Station to) {
        return Coordinates.distanceMeters(from.getLatitude(), from.getLongitude(), to.getLatitude(), to.getLongitude());
    }

    /** A joined train obeys the rule for rare trains like any other ({@link RareTrainFilter}). */
    private List<Link> withoutRare(List<Link> links) {
        Map<Cut, ServiceDays> daysByCut = new HashMap<>();
        links.forEach(link -> daysByCut.merge(cutOf(link), link.days(), ServiceDays::union));
        return links.stream().filter(link -> RareTrainFilter.runsOftenEnough(daysByCut.get(cutOf(link)),
                Math.min(trips.get(link.from()).minRunningDays(), trips.get(link.to()).minRunningDays()))).toList();
    }

    private Cut cutOf(Link link) {
        Trip first = trips.get(link.from());
        Trip second = trips.get(link.to());
        return new Cut(numbers[link.from()], second.stationIndexes()[link.joinStop()],
                first.arrivalSeconds(link.keptStops() - 1), second.departureSeconds(link.joinStop()));
    }

    private static String routeName(Trip trip) {
        return Arrays.stream(trip.legConnections()).filter(Objects::nonNull).findFirst()
                .map(Connection::getRouteName).orElse(null);
    }

    private static boolean within(int minutes, int seconds, int otherSeconds) {
        return Math.abs(seconds - otherSeconds) <= minutes * GtfsTime.SECONDS_PER_MINUTE;
    }
}
