package com.railradius.service;

import com.railradius.service.RailTripReader.RailRoute;
import com.railradius.service.RailTripReader.RailTrip;
import com.railradius.util.GtfsTime;
import com.railradius.util.ResourceLines;
import com.railradius.util.StopIds;
import lombok.extern.slf4j.Slf4j;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * The places where a feed ends a train in the middle of its line and lets it go on as another trip, from
 * {@code through-places.txt} (#396), as Sydney's feed does at Central. Passengers stay on board there, so the two trips
 * are paired as by an in-seat transfer ({@link SeatTransfers}). By block, the next trip is the vehicle's next one
 * ({@code block_id}); by line, in a feed without blocks, one of the same line and operator; by train, one of the same
 * name whoever runs it, such as the Glacier Express. Each leaves soon, and not back the way the train came. Where the
 * two trips meet between two stations, each ending at its own, the file names both ({@link NextStation}), and
 * {@link ThroughTrainLinks} joins the trips of one train number.
 */
@Slf4j
final class ThroughPlaces {

    private static final String RESOURCE = "/through-places.txt";
    private static final String SEPARATOR = ";";
    private static final String LINE_SEPARATOR = ",";
    private static final String BY_BLOCK = "block";
    private static final String BY_LINE = "line";
    private static final String BY_TRAIN = "train";
    private static final String BY_NEXT_STATION = "next";
    // Sydney's go on within 7 min, Hamburg's after 2 and most Swiss lines' within 3, the others by their line's wait
    private static final int MAX_BLOCK_WAIT_MINUTES = 10;
    private static final int MAX_LINE_WAIT_MINUTES = 3;

    /** {@code stop} is the feed's parent_station, else its stop_id. */
    private record Place(String stop, String how, Set<String> lines, int maxWaitMinutes) {}

    /** Two stations next to each other, by the ID of a stop: one train's trips end at one and go on from the other. */
    record NextStation(String stopId, String nextStopId) {}

    /** A trip by its raw ID, with its first and last two places. */
    private record Ends(String tripId, String first, String second, int departureSeconds, String beforeLast,
                        String last, int arrivalSeconds, RailRoute route, String blockId) {

        /** What a trip has to share with this one to be the same train going on; null if nothing can be. */
        private Object goesOnBy(Place place) {
            return switch (place.how()) {
                case BY_BLOCK -> blockId;
                case BY_LINE -> Arrays.asList(route.name(), route.longName(), route.agencyId());
                default -> Arrays.asList(route.name(), route.longName());
            };
        }
    }

    /** A feed's trips and stops as read. */
    record Feed(String source, RailStopTimes rows, Map<String, RailTrip> trips, Map<String, RailRoute> routes,
                Map<String, GtfsStopLoader.GtfsStop> stops) {

        private String placeOf(int row) {
            String stopId = rows.stopId(rows.stop(row));
            GtfsStopLoader.GtfsStop stop = stops.get(stopId);
            return stop == null || stop.parentStation() == null ? stopId : stop.parentStation();
        }

        private RailRoute routeOf(String tripId) {
            return routes.get(trips.get(tripId).routeId());
        }
    }

    // By source
    private final Map<String, List<Place>> places = new HashMap<>();
    private final List<NextStation> nextStations = new ArrayList<>();

    ThroughPlaces() {
        for (String line : ResourceLines.read(RESOURCE)) {
            String[] fields = line.split(SEPARATOR, -1);
            String how = fields.length < 4 ? "" : fields[2];
            if (how.equals(BY_NEXT_STATION) && fields.length == 4) {
                nextStations.add(new NextStation(StopIds.of(fields[0], fields[1]), fields[3]));
            } else if (how.equals(BY_BLOCK) && fields.length == 4) {
                addPlace(fields, MAX_BLOCK_WAIT_MINUTES);
            } else if ((how.equals(BY_LINE) || how.equals(BY_TRAIN)) && fields.length <= 5) {
                addPlace(fields, fields.length == 5 ? Integer.parseInt(fields[4]) : MAX_LINE_WAIT_MINUTES);
            } else {
                throw new IllegalStateException("Bad line in through-places.txt: " + line);
            }
        }
    }

    private void addPlace(String[] fields, int maxWaitMinutes) {
        places.computeIfAbsent(fields[0], k -> new ArrayList<>()).add(new Place(fields[1], fields[2],
                Set.of(fields[3].split(LINE_SEPARATOR)), maxWaitMinutes));
    }

    List<NextStation> nextStations() {
        return nextStations;
    }

    /** The pairs of the feed's trips of which the first goes on as the second at a listed place. */
    List<SeatTransfers.Pair> pairs(Feed feed) {
        List<SeatTransfers.Pair> pairs = new ArrayList<>();
        for (Place place : places.getOrDefault(feed.source(), List.of())) {
            List<SeatTransfers.Pair> here = pairsAt(place, feed);
            if (here.isEmpty()) {
                FeedWarnings.warn(log, "  through-places.txt: no train goes on at {} (lines {})", place.stop(),
                        place.lines());
            }
            pairs.addAll(here);
        }
        return pairs;
    }

    private static List<SeatTransfers.Pair> pairsAt(Place place, Feed feed) {
        List<Ends> arriving = new ArrayList<>();
        Map<Object, List<Ends>> leaving = new HashMap<>();
        // The rows may hold trips that were dropped since, as rare
        feed.rows().forEachTrip(tripId -> feed.trips().containsKey(tripId) && isListed(place, feed.routeOf(tripId)),
                (tripId, firstRun) -> {
                    Ends ends = endsOf(tripId, firstRun, feed);
                    if (ends == null || ends.goesOnBy(place) == null) return;
                    if (ends.last().equals(place.stop())) arriving.add(ends);
                    if (ends.first().equals(place.stop())) {
                        leaving.computeIfAbsent(ends.goesOnBy(place), k -> new ArrayList<>()).add(ends);
                    }
                }, (tripId, stopId) -> {});
        int maxWaitSeconds = place.maxWaitMinutes() * GtfsTime.SECONDS_PER_MINUTE;
        List<SeatTransfers.Pair> pairs = new ArrayList<>();
        for (Ends first : arriving) {
            // All that fit, not only the first to leave: a train may divide here and go on as both
            for (Ends next : leaving.getOrDefault(first.goesOnBy(place), List.of())) {
                if (next != first && !next.second().equals(first.beforeLast())
                        && GtfsTime.waitSeconds(first.arrivalSeconds(), next.departureSeconds()) <= maxWaitSeconds) {
                    pairs.add(new SeatTransfers.Pair(StopIds.of(feed.source(), first.tripId()),
                            StopIds.of(feed.source(), next.tripId()), true));
                }
            }
        }
        return pairs;
    }

    private static boolean isListed(Place place, RailRoute route) {
        return route != null && (route.name() != null && place.lines().contains(route.name())
                || route.longName() != null && place.lines().contains(route.longName()));
    }

    /** Null for a trip of one stop, or one without the times at its ends. */
    private static Ends endsOf(String tripId, int firstRun, Feed feed) {
        RailStopTimes rows = feed.rows();
        List<Integer> inOrder = new ArrayList<>();
        for (int run = firstRun; run != RailStopTimes.NO_RUN; run = rows.nextRun(run)) {
            for (int row = rows.runStart(run); row < rows.runEnd(run); row++) inOrder.add(row);
        }
        if (inOrder.size() < 2) return null;
        inOrder.sort(Comparator.comparingInt(rows::sequence));
        int departure = rows.departureSeconds(inOrder.getFirst());
        int arrival = rows.arrivalSeconds(inOrder.getLast());
        if (departure == UntimedStops.NO_TIME || arrival == UntimedStops.NO_TIME) return null;
        return new Ends(tripId, feed.placeOf(inOrder.getFirst()), feed.placeOf(inOrder.get(1)), departure,
                feed.placeOf(inOrder.get(inOrder.size() - 2)), feed.placeOf(inOrder.getLast()), arrival,
                feed.routeOf(tripId), feed.trips().get(tripId).blockId());
    }
}
