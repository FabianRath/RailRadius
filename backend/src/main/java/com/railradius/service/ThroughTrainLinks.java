package com.railradius.service;

import com.railradius.service.MergedTrips.Trip;
import com.railradius.util.GtfsTime;
import lombok.extern.slf4j.Slf4j;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.TreeMap;
import java.util.function.Consumer;
import java.util.function.Predicate;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

/**
 * Finds the trips that run on as another ({@link ThroughTrains}). One does where
 * <ul>
 * <li>its feed says so ({@link SeatTransfers}), or does at a listed place ({@link ThroughPlaces}), or
 * <li>the other has the same train number ({@link TrainNumber}) and leaves the station it ends at within
 * {@link #MAX_STOP_MINUTES}, at night {@link #MAX_NIGHT_STOP_MINUTES}, or the next one within
 * {@link #MAX_HOP_MINUTES} where the two are listed ({@link ThroughPlaces.NextStation}): two parts that meet between
 * two stations, or
 * <li>the other has the same number, starts at a station on its way and passes its last one, at the same times: two
 * feeds that each have a part of the train, overlapping around the border.
 * </ul>
 * A number joins only trips of the feeds whose numbers name a train ({@link TrainNumberFeeds}), and in some countries
 * parts of one line only where the feed gives them one block. A trip does not run on as one that mostly goes back the
 * way it came, nor, under another number, as one that brings it back near its start ({@link WayForward}). Nor does it
 * by number where two trains with that number leave (or arrive) at different times on the day: the number is then a
 * line's; or where another train of that number passes: the parts are then its connections.
 * <p>
 * At a listed place the train is known to go on, so none of this rejects it: it takes the next trip's stops as far as
 * they still lead on ({@link WayForward#stopsLeadingOn}: Sydney's City Circle ends at Central again, its T9 comes back
 * near its start). As a ride further on would read as direct and hide a much faster change, the next trip then runs
 * whole as well, and the joined train has a copy of its first stops.
 */
@Slf4j
final class ThroughTrainLinks {

    static final int MAX_STOP_MINUTES = 45;
    // Night trains wait for the morning or for through coaches: Berlin-Wien stands in Břeclav for 117 minutes. By day
    // such a wait is another train of the number (Denmark's 252 at Roskilde), and another feed mostly has it whole
    static final int MAX_NIGHT_STOP_MINUTES = 120;
    private static final int NIGHT_END_SECONDS = 6 * GtfsTime.SECONDS_PER_HOUR;
    // An in-seat transfer needs no guess. Only a stop that could be a day's turnround is left out
    static final int MAX_SEATED_STOP_MINUTES = 180;
    static final int MAX_HOP_MINUTES = 10;
    private static final int NOT_JOINING = -1;
    // Feeds differ by a minute or two in the times of a train they share
    private static final int SAME_TIME_MINUTES = 2;
    // A line's trains leave further apart than two feeds' times of one train (up to 9 min, at Salzburg)
    private static final int SAME_TRAIN_MINUTES = 10;
    private static final TrainNumberFeeds NUMBER_FEEDS = FeedRules.APP.numberFeeds();

    /**
     * A pair of the trips, by their places in the list, that the feed joins, with the days of the feed's own two
     * trips: a merged trip may run on more. {@code atPlace} as {@link SeatTransfers.Pair}'s.
     */
    record SeatPair(int from, ServiceDays fromDays, int to, ServiceDays toDays, boolean atPlace) {}

    /**
     * Trip {@code from} runs on as {@code to} on {@code days} (from's days): its first {@code keptStops} stops, then
     * to's from stop {@code joinStop} on, which is the same station or the listed next one. With {@code copiedStops}
     * above 0 the joined train has only to's first that many stops, and to runs as a train of its own as well.
     */
    record Link(int from, int to, int keptStops, int joinStop, int dayShift, ServiceDays days, String rule,
                int copiedStops) {

        /** The start of a joined train: the trip from its first stop, which no other one runs on as. */
        static Link alone(int trip, ServiceDays days) {
            return new Link(trip, trip, 0, 0, 0, days, "", 0);
        }

        boolean isCopy() {
            return copiedStops > 0;
        }

        private Link copying(int stops) {
            return new Link(from, to, keptStops, joinStop, dayShift, days, rule, stops);
        }

        private Link on(ServiceDays newDays) {
            return new Link(from, to, keptStops, joinStop, dayShift, newDays, rule, copiedStops);
        }
    }

    /** One train as passengers see it: its number, where it was cut, and when it arrives and leaves there. */
    private record Cut(String number, int station, int arrivalSeconds, int departureSeconds) {}

    private final RailNetwork network;
    private final WayForward way;
    private final List<Trip> trips;
    private final String[] numbers;
    // By trip the number of its train number, NOT_JOINING for a trip its number joins to no other
    private final int[] numberIndexes;
    // The trips their number can join to another, by numberAt their first station
    private final IntsByKey starting = new IntsByKey();
    // By station the one a listed train goes on from, both ways
    private final Map<Integer, Integer> nextStations = new HashMap<>();

    private ThroughTrainLinks(List<Trip> trips, RailNetwork network) {
        this.network = network;
        this.way = new WayForward(network);
        this.trips = trips;
        this.numbers = trips.parallelStream().map(ThroughTrainLinks::numberOf).toArray(String[]::new);
        this.numberIndexes = new int[numbers.length];
        Map<String, Integer> indexes = new HashMap<>();
        for (int trip = 0; trip < numbers.length; trip++) {
            if (numbers[trip] == null || !namesTrains(trips.get(trip))) {
                numberIndexes[trip] = NOT_JOINING;
                continue;
            }
            numberIndexes[trip] = indexes.computeIfAbsent(numbers[trip], number -> indexes.size());
            starting.add(numberAt(trip, trips.get(trip).station(0)), trip);
        }
        for (ThroughPlaces.NextStation pair : FeedRules.APP.throughPlaces().nextStations()) {
            String first = network.stationOf(pair.stopId());
            String second = network.stationOf(pair.nextStopId());
            if (network.getStation(first) == null || network.getStation(second) == null) continue;
            nextStations.put(network.stationNumber(first), network.stationNumber(second));
            nextStations.put(network.stationNumber(second), network.stationNumber(first));
        }
    }

    /** Every link between two of the trips, once, with the trips as their places in the list. */
    static List<Link> find(List<Trip> trips, List<SeatPair> seatPairs, RailNetwork network) {
        ThroughTrainLinks finder = new ThroughTrainLinks(trips, network);
        List<Link> links = new ArrayList<>();
        links.addAll(finder.bySeatPairs(seatPairs));
        links.addAll(finder.byNumber());
        links.addAll(finder.byOverlap());
        links.addAll(finder.byNextStation(links));
        List<Link> found = merged(links);
        List<Link> kept = finder.withoutRare(found);
        log.info("Through trains: {} links between trips of cut trains {}, {} dropped as rare", kept.size(),
                kept.stream().collect(Collectors.groupingBy(Link::rule, TreeMap::new, Collectors.counting())),
                found.size() - kept.size());
        return kept;
    }

    /** The trip's bare train number, null if it has none. */
    static String numberOf(Trip trip) {
        if (trip.stopCount() < 2) return null;
        return TrainNumber.of(trip.info(), trip.routeName()).orElse(null);
    }

    /** The trip's bare train number if it can join the trip to another, else null. */
    static String joiningNumber(Trip trip) {
        return namesTrains(trip) ? numberOf(trip) : null;
    }

    private static boolean namesTrains(Trip trip) {
        return NUMBER_FEEDS.contains(trip.source());
    }

    /** Links that several rules found, once, on the days of all of them. */
    private static List<Link> merged(List<Link> links) {
        Map<Link, Link> byPlace = new LinkedHashMap<>();
        for (Link link : links) {
            Link place = new Link(link.from(), link.to(), link.keptStops(), link.joinStop(), link.dayShift(),
                    null, null, link.copiedStops());
            byPlace.merge(place, link, (known, same) -> known.on(known.days().union(same.days())));
        }
        return List.copyOf(byPlace.values());
    }

    private List<Link> bySeatPairs(List<SeatPair> seatPairs) {
        List<Link> links = new ArrayList<>();
        for (SeatPair pair : seatPairs) {
            (pair.atPlace() ? atPlace(pair) : inSeat(pair)).ifPresent(links::add);
        }
        return links;
    }

    private Optional<Link> inSeat(SeatPair pair) {
        Trip first = trips.get(pair.from());
        Trip second = trips.get(pair.to());
        boolean sameTrain = numbers[pair.from()] != null && numbers[pair.from()].equals(numbers[pair.to()]);
        if (!sameTrain && way.turnsRound(first, second, WayForward.MIN_IN_SEAT) || WayForward.goesBack(first, second)) {
            return Optional.empty();
        }
        return endToStart(pair.from(), pair.fromDays(), pair.to(), pair.toDays(), "seat", MAX_SEATED_STOP_MINUTES);
    }

    /** At a listed place the train goes on, with the next trip's stops as far as they lead on (class comment). */
    private Optional<Link> atPlace(SeatPair pair) {
        Trip second = trips.get(pair.to());
        int leading = way.stopsLeadingOn(trips.get(pair.from()), second);
        // The first stop is where they meet
        if (leading < 2) return Optional.empty();
        return endToStart(pair.from(), pair.fromDays(), pair.to(), pair.toDays(), "place", MAX_SEATED_STOP_MINUTES)
                .map(link -> leading == second.stopCount() ? link : link.copying(leading));
    }

    /** Pairs of the same number that end and start at one station, on the days where no other could be meant. */
    private List<Link> byNumber() {
        IntsByKey ending = ending(trip -> true);
        long[] cuts = Arrays.stream(ending.keys()).filter(starting::contains).toArray();
        IntsByKey passing = passing(cuts);
        return Arrays.stream(cuts).parallel().boxed()
                .flatMap(cut -> linksAt(ending.get(cut), starting.get(cut), passing.get(cut)).stream()).toList();
    }

    /**
     * As {@link #byNumber}, for parts that end and start at two listed stations next to each other, on the days where
     * no other feed has the train: whole, or the rest of it from the first station on (the links found so far).
     */
    private List<Link> byNextStation(List<Link> found) {
        IntsByKey ending = ending(trip -> nextStations.containsKey(trip.lastStation()));
        IntsByKey passing = passing(ending.keys());
        List<Link> links = new ArrayList<>();
        for (long end : ending.keys()) {
            // A key's lower half is the station
            long start = end - (int) end + nextStations.get((int) end);
            int[] passingHere = passing.get(end);
            linksAt(ending.get(end), starting.get(start), passingHere).stream()
                    .map(link -> withoutDaysOf(found, passingHere, link)).filter(link -> !link.days().isEmpty())
                    .forEach(links::add);
        }
        return links;
    }

    private Link withoutDaysOf(List<Link> found, int[] passing, Link link) {
        ServiceDays days = link.days();
        for (Link other : found) {
            if (other.from() == link.from() || other.to() == link.to() && other.dayShift() == link.dayShift()) {
                days = days.minus(other.days());
            }
        }
        for (int other : passing) {
            Trip whole = trips.get(other);
            if (callsAt(whole, trips.get(link.from()).station(0))
                    && callsAt(whole, trips.get(link.to()).lastStation())) {
                days = days.minus(whole.days());
            }
        }
        return link.on(days);
    }

    /** These trips, by {@link #numberAt} their last station. */
    private IntsByKey ending(Predicate<Trip> wanted) {
        IntsByKey ending = new IntsByKey();
        for (int i = 0; i < trips.size(); i++) {
            if (joinsByNumber(i) && wanted.test(trips.get(i))) ending.add(numberAt(i, trips.get(i).lastStation()), i);
        }
        return ending;
    }

    /** The links between the trips of one number that end at a station and those that start there. */
    private List<Link> linksAt(int[] ending, int[] starting, int[] passing) {
        List<Link> here = new ArrayList<>();
        for (int first : ending) {
            for (int second : starting) {
                if (first == second) continue;
                Trip next = trips.get(second);
                endToStart(first, trips.get(first).days(), second, next.days(), "number",
                        maxStopMinutes(trips.get(first), next))
                        .filter(link -> !WayForward.goesBack(trips.get(first), next)
                                && !way.turnsRound(trips.get(first), next, WayForward.MIN_BY_NUMBER))
                        .ifPresent(here::add);
            }
        }
        List<Link> links = new ArrayList<>();
        for (Link link : here) {
            Trip first = trips.get(link.from());
            Trip second = trips.get(link.to());
            if (lacksBlock(first, second) || mayEndForAChange(first, second)) continue;
            ServiceDays clear = link.days();
            for (Link other : here) {
                if (contradicts(link, other)) clear = clear.minus(other.days());
            }
            for (int whole : passing) {
                if (isAnotherTrain(whole, link)) clear = clear.minus(trips.get(whole).days());
            }
            if (!clear.isEmpty()) links.add(link.on(clear));
        }
        return links;
    }

    /** A trip's train number with a station, as the key of an {@link IntsByKey}. */
    private long numberAt(int trip, int station) {
        return (long) numberIndexes[trip] << Integer.SIZE | station;
    }

    /** The trips of a number that call at one of these places on their way, by the place. */
    private IntsByKey passing(long[] places) {
        IntsByKey wanted = new IntsByKey();
        for (long place : places) wanted.add(place, 0);
        IntsByKey passing = new IntsByKey();
        for (int i = 0; i < trips.size(); i++) {
            if (!joinsByNumber(i)) continue;
            for (int stop = 1; stop < trips.get(i).stopCount() - 1; stop++) {
                long at = numberAt(i, trips.get(i).station(stop));
                if (wanted.contains(at)) passing.add(at, i);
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
        int cut = second.station(0);
        boolean passes = false;
        for (int stop = 0; stop < whole.stopCount(); stop++) {
            int station = whole.station(stop);
            if (station != cut) {
                if (callsAt(first, station) || callsAt(second, station)) return false;
            } else if (within(SAME_TRAIN_MINUTES, whole.departureSeconds(stop), second.departureSeconds(0))) {
                passes = true;
            }
        }
        return passes;
    }

    private static boolean callsAt(Trip trip, int station) {
        for (int stop = 0; stop < trip.stopCount(); stop++) {
            if (trip.station(stop) == station) return true;
        }
        return false;
    }

    private boolean joinsByNumber(int trip) {
        return numberIndexes[trip] != NOT_JOINING;
    }

    /** Whether the two are of one line inside a country where the number needs the feed's block, and have none. */
    private boolean lacksBlock(Trip first, Trip second) {
        String country = network.station(first.station(0)).getCountry();
        if (!NUMBER_FEEDS.needsBlockIn(country) || !Objects.equals(first.routeName(), second.routeName())) return false;
        boolean inside = isInside(country, first) && isInside(country, second);
        return inside && (first.vehicleRun() == null || !first.vehicleRun().equals(second.vehicleRun()));
    }

    private boolean isInside(String country, Trip trip) {
        return IntStream.range(0, trip.stopCount())
                .allMatch(stop -> country.equals(network.station(trip.station(stop)).getCountry()));
    }

    /**
     * Whether a railway's line that leaves such a country may end here for a change into a train of its number, as RB23
     * to Świnoujście does at Zinnowitz on some days: the feed names no block for either part. One block or two are no
     * sign of it, as trains get another at some stations (RB6 at Mittenwald).
     */
    private boolean mayEndForAChange(Trip first, Trip second) {
        String source = first.source();
        return NUMBER_FEEDS.needsBlocks(source) && source.equals(second.source())
                && NUMBER_FEEDS.needsBlockIn(network.station(second.station(0)).getCountry())
                && Objects.equals(first.routeName(), second.routeName())
                && Objects.equals(first.info().operator(), second.info().operator())
                && first.vehicleRun() == null && second.vehicleRun() == null;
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

    private static int maxStopMinutes(Trip first, Trip next) {
        boolean leavesAtNight = Math.floorMod(next.departureSeconds(0), GtfsTime.SECONDS_PER_DAY) < NIGHT_END_SECONDS;
        return leavesAtNight && first.source().equals(next.source()) ? MAX_NIGHT_STOP_MINUTES : MAX_STOP_MINUTES;
    }

    private Optional<Link> endToStart(int from, ServiceDays fromDays, int to, ServiceDays toDays, String rule,
                                      int maxStopMinutes) {
        Trip first = trips.get(from);
        Trip second = trips.get(to);
        int arrival = first.lastArrivalSeconds();
        int departure = second.departureSeconds(0);
        boolean here = first.lastStation() == second.station(0);
        if (first.isTheoretical() != second.isTheoretical() || arrival == TimetableStore.NO_LEG
                || departure == TimetableStore.NO_LEG || !here && !isNext(first.lastStation(), second.station(0))) {
            return Optional.empty();
        }
        int dayShift = GtfsTime.daysToDeparture(arrival, departure);
        int stopMinutes = GtfsTime.waitSeconds(arrival, departure) / GtfsTime.SECONDS_PER_MINUTE;
        if (dayShift < 0 || stopMinutes > (here ? maxStopMinutes : MAX_HOP_MINUTES)) return Optional.empty();
        ServiceDays days = fromDays.intersect(toDays, dayShift);
        if (days.isEmpty()) return Optional.empty();
        return Optional.of(new Link(from, to, first.stopCount(), 0, dayShift, days, rule, 0));
    }

    private boolean isNext(int station, int other) {
        return Objects.equals(nextStations.get(station), other);
    }

    /** Pairs of the same number where the second starts on the way of the first and passes its last station. */
    private List<Link> byOverlap() {
        return IntStream.range(0, trips.size()).parallel().filter(this::joinsByNumber).boxed()
                .<Link>mapMulti(this::addOverlaps).toList();
    }

    private void addOverlaps(int from, Consumer<Link> links) {
        for (int stop = 1; stop < trips.get(from).stopCount() - 1; stop++) {
            for (int to : starting.get(numberAt(from, trips.get(from).station(stop)))) {
                if (to != from) overlap(from, stop, to).ifPresent(links);
            }
        }
    }

    private Optional<Link> overlap(int from, int stop, int to) {
        Trip first = trips.get(from);
        Trip second = trips.get(to);
        int lastArrival = first.lastArrivalSeconds();
        if (first.isTheoretical() != second.isTheoretical() || lastArrival == TimetableStore.NO_LEG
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
        while (end < second.stopCount() - 1 && second.station(end) != first.lastStation()) end++;
        if (end == second.stopCount() - 1 || !within(SAME_TIME_MINUTES, lastArrival,
                second.arrivalSeconds(end) + shiftSeconds)) {
            return Optional.empty();
        }
        ServiceDays days = first.days().intersect(second.days(), dayShift);
        if (days.isEmpty()) return Optional.empty();
        // Between the two shared stations, the feed with more stops has the train
        return Optional.of(first.stopCount() - 1 - stop > end
                ? new Link(from, to, first.stopCount(), end, dayShift, days, "overlap", 0)
                : new Link(from, to, stop + 1, 0, dayShift, days, "overlap", 0));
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
        return new Cut(numbers[link.from()], second.station(link.joinStop()),
                first.arrivalSeconds(link.keptStops() - 1), second.departureSeconds(link.joinStop()));
    }

    private static boolean within(int minutes, int seconds, int otherSeconds) {
        return Math.abs(seconds - otherSeconds) <= minutes * GtfsTime.SECONDS_PER_MINUTE;
    }
}
