package com.railradius.service;

import com.railradius.service.MergedTrips.Trip;
import com.railradius.service.ThroughTrainLinks.Link;
import com.railradius.service.ThroughTrainLinks.SeatPair;
import com.railradius.util.GtfsTime;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * Joins the trains that feeds cut in parts, at a border or where the line changes: in the search each cut would be a
 * change, and one the minimum change time mostly forbids. {@link ThroughTrainLinks} finds which trip runs on as which.
 * The joined train runs on the days both parts run; each part keeps its other days as a trip of its own. Where a train
 * goes on with a copy of the next trip's first stops only (a link's {@code copiedStops}), that trip runs as ever and
 * nobody boards in the copy, so no ride is offered twice.
 */
final class ThroughTrains {

    private static final int MAX_PARTS = 8;
    static final String PART_SEPARATOR = "+";
    /** Between a train's ID and that of the trip it goes on with a copy of ({@link DailyTrains} counts no copy). */
    static final String COPY_SEPARATOR = ">";
    /** Between the IDs of two feeds' copies of one train ({@link TrainCopies}). */
    static final String SAME_TRAIN_SEPARATOR = "=";
    /** As a regular expression. */
    static final String ANY_SEPARATOR = "[" + PART_SEPARATOR + COPY_SEPARATOR + SAME_TRAIN_SEPARATOR + "]";

    /** A part of a joined train: the trip from stop first to stop end, dayShift days after the first part's. */
    private record Section(Trip trip, int first, int end, int dayShift, boolean isCopy) {}

    /** A trip taken so far for a train, dayShift days after the train began. */
    private record Taken(int trip, int dayShift) {}

    private final RailNetwork network;
    private final List<Trip> trips;
    // By trip, only of those that run on
    private final Map<Integer, List<Link>> linksFrom = new HashMap<>();
    private final ServiceDays[] daysAsLaterPart;
    private final List<Trip> result = new ArrayList<>();
    private final TripColumns joinedTrips = new TripColumns();

    private ThroughTrains(List<Trip> trips, RailNetwork network) {
        this.network = network;
        this.trips = trips;
        this.daysAsLaterPart = new ServiceDays[trips.size()];
    }

    /** The trips with cut trains joined, each joined trip where its first part was. */
    static List<Trip> joined(List<Trip> trips, List<SeatPair> seatPairs, RailNetwork network) {
        ThroughTrains through = new ThroughTrains(trips, network);
        ThroughTrainLinks.find(trips, seatPairs, network).forEach(through::addLink);
        for (int trip = 0; trip < trips.size(); trip++) through.addTrainsStartingWith(trip);
        return through.result;
    }

    private void addLink(Link link) {
        linksFrom.computeIfAbsent(link.from(), k -> new ArrayList<>()).add(link);
        if (link.isCopy()) return;
        ServiceDays days = link.days().movedLater(link.dayShift());
        ServiceDays known = daysAsLaterPart[link.to()];
        daysAsLaterPart[link.to()] = known == null ? days : known.union(days);
    }

    private void addTrainsStartingWith(int trip) {
        if (daysAsLaterPart[trip] == null && !linksFrom.containsKey(trip)) {
            result.add(trips.get(trip));
            return;
        }
        ServiceDays days = trips.get(trip).days();
        if (daysAsLaterPart[trip] != null) days = days.minus(daysAsLaterPart[trip]);
        if (days.isEmpty() && !trips.get(trip).days().isEmpty()) return;
        extend(List.of(Link.alone(trip, days)), days, 0, List.of(new Taken(trip, 0)));
    }

    /**
     * Adds the trains that begin with these parts on these days (the first part's), each with all its later parts.
     * {@code taken} ends with the last part and also holds the trips before the last cut in {@link #MAX_PARTS}.
     */
    private void extend(List<Link> parts, ServiceDays days, int dayShift, List<Taken> taken) {
        Link last = parts.getLast();
        ServiceDays rest = days;
        for (Link next : linksFrom.getOrDefault(last.to(), List.of())) {
            ServiceDays common = days.intersect(next.days(), dayShift);
            Taken onward = new Taken(next.to(), taken.getLast().dayShift() + next.dayShift());
            // Links in a ring, of trips that take no time, would run round on the same days without end
            if (common.isEmpty() || taken.contains(onward)) continue;
            if (next.isCopy()) {
                // The train ends in the copy; where it can't be joined, both run as they are
                if (parts.size() < MAX_PARTS && next.keptStops() > last.joinStop() + 1) {
                    rest = rest.minus(common);
                    result.add(train(Stream.concat(parts.stream(), Stream.of(next)).toList(), common));
                }
                continue;
            }
            List<Taken> takenOn = Stream.concat(taken.stream(), Stream.of(onward)).toList();
            if (parts.size() == MAX_PARTS || next.keptStops() <= last.joinStop() + 1) {
                // Not joined here, but the later part must still run on these days
                extend(List.of(Link.alone(next.to(), common)), common.movedLater(dayShift + next.dayShift()), 0,
                        takenOn);
                continue;
            }
            rest = rest.minus(common);
            List<Link> longer = Stream.concat(parts.stream(), Stream.of(next)).toList();
            extend(longer, common, dayShift + next.dayShift(), takenOn);
        }
        if (!rest.isEmpty() || days.isEmpty()) result.add(train(parts, rest));
    }

    private Trip train(List<Link> links, ServiceDays days) {
        Trip first = trips.get(links.getFirst().to());
        if (links.size() == 1) {
            if (days == first.days()) return first;
            return first.withDays(days, first.ownDays().intersect(days, 0));
        }
        List<Section> sections = sections(links);
        DataQuality quality = sections.stream().map(section -> section.trip().quality())
                .reduce(DataQuality::lessExact).orElseThrow();
        int minRunningDays = sections.stream().mapToInt(section -> section.trip().minRunningDays()).min()
                .orElseThrow();
        String tripId = sections.getFirst().trip().tripId() + sections.stream().skip(1)
                .map(part -> (part.isCopy() ? COPY_SEPARATOR : PART_SEPARATOR) + part.trip().tripId())
                .collect(Collectors.joining());
        int index = joinedTrips.add(tripId, info(sections), first.routeName(), null,
                quality.in(first.qualityBits()), days);
        addStops(index, sections);
        return new Trip(joinedTrips, index, minRunningDays);
    }

    /** Each link's trip up to its last stop, or, where the next one takes over, to that one, which comes from there. */
    private List<Section> sections(List<Link> links) {
        List<Section> sections = new ArrayList<>(links.size());
        int dayShift = 0;
        for (int i = 0; i < links.size(); i++) {
            Link link = links.get(i);
            Trip trip = trips.get(link.to());
            dayShift += link.dayShift();
            int stops = link.isCopy() ? link.copiedStops() : trip.stopCount();
            int end = (i + 1 < links.size() ? links.get(i + 1).keptStops() : stops) - 1;
            sections.add(new Section(trip, link.joinStop(), end, dayShift, link.isCopy()));
        }
        return sections;
    }

    private TripInfo info(List<Section> sections) {
        return JoinedTrainInfo.of(sections.stream().map(part -> new JoinedTrainInfo.Part(part.trip().info(),
                ThroughTrainLinks.numberOf(part.trip()), network.station(part.trip().station(part.end())).getName(),
                later(part.trip().arrivalSeconds(part.end()), part.dayShift()))).toList());
    }

    private void addStops(int joined, List<Section> sections) {
        List<String> legRouteNames = new ArrayList<>();
        // Where a part takes over, the train arrives as the part before does
        int arrival = TimetableStore.NO_LEG;
        for (int i = 0; i < sections.size(); i++) {
            Section part = sections.get(i);
            Trip trip = part.trip();
            for (int stop = part.first(); stop < part.end(); stop++) {
                byte access = trip.access(stop);
                if (stop == part.first() && i > 0) {
                    Section before = sections.get(i - 1);
                    access = meetsAtOneStation(before, part) ? accessAtCut(before.trip(), before.end(), trip, stop)
                            : (byte) (access & StopAccess.NO_BOARDING);
                }
                joinedTrips.addStop(trip.station(stop), arrival,
                        later(trip.departureSeconds(stop), part.dayShift()), inPart(part, access));
                arrival = later(trip.arrivalSeconds(stop + 1), part.dayShift());
                legRouteNames.add(trip.routeName());
            }
            if (i + 1 < sections.size() && !meetsAtOneStation(part, sections.get(i + 1))) {
                arrival = addHop(part, sections.get(i + 1), arrival);
                legRouteNames.add(trip.routeName());
            }
        }
        Section tail = sections.getLast();
        joinedTrips.addStop(tail.trip().station(tail.end()), arrival, TimetableStore.NO_LEG,
                inPart(tail, tail.trip().access(tail.end())));
        joinedTrips.setLegRouteNames(joined, legRouteNames);
    }

    private static boolean meetsAtOneStation(Section part, Section next) {
        return part.trip().station(part.end()) == next.trip().station(next.first());
    }

    /**
     * The part's last stop, where it goes on to the next one's first station ({@link ThroughPlaces.NextStation});
     * returns when it arrives there. Neither feed says when it leaves the one or reaches the other.
     */
    private int addHop(Section part, Section next, int arrival) {
        joinedTrips.addStop(part.trip().station(part.end()), arrival, arrival,
                (byte) (part.trip().access(part.end()) & StopAccess.NO_ALIGHTING));
        return later(next.trip().departureSeconds(next.first()), next.dayShift());
    }

    /** Nobody boards in a copy: who is there boards the trip itself. */
    private static byte inPart(Section part, byte access) {
        return part.isCopy() ? (byte) (access | StopAccess.NO_BOARDING) : access;
    }

    /** Where a train was cut, passengers leave as the earlier part allows it and board as the later one does. */
    private static byte accessAtCut(Trip earlier, int lastStop, Trip later, int firstStop) {
        return (byte) (earlier.access(lastStop) & StopAccess.NO_ALIGHTING
                | later.access(firstStop) & StopAccess.NO_BOARDING);
    }

    private static int later(int seconds, int days) {
        return seconds == TimetableStore.NO_LEG ? seconds : seconds + days * GtfsTime.SECONDS_PER_DAY;
    }
}
