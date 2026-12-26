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
 * The joined train runs on the days both parts run; each part keeps its other days as a trip of its own.
 */
final class ThroughTrains {

    private static final int MAX_PARTS = 8;
    private static final String PART_SEPARATOR = "+";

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
        through.shareInfos();
        return through.result;
    }

    private void addLink(Link link) {
        linksFrom.computeIfAbsent(link.from(), k -> new ArrayList<>()).add(link);
        ServiceDays days = link.days().movedLater(link.dayShift());
        ServiceDays known = daysAsLaterPart[link.to()];
        daysAsLaterPart[link.to()] = known == null ? days : known.union(days);
    }

    /** One trip ID has one info: where parts are joined in several ways, that of the last. */
    private void shareInfos() {
        Map<String, TripInfo> infos = new HashMap<>();
        for (int trip = 0; trip < joinedTrips.tripCount(); trip++) {
            infos.put(joinedTrips.id(trip), joinedTrips.info(trip));
        }
        for (int trip = 0; trip < joinedTrips.tripCount(); trip++) {
            joinedTrips.setInfo(trip, infos.get(joinedTrips.id(trip)));
        }
    }

    private void addTrainsStartingWith(int trip) {
        if (daysAsLaterPart[trip] == null && !linksFrom.containsKey(trip)) {
            result.add(trips.get(trip));
            return;
        }
        ServiceDays days = trips.get(trip).days();
        if (daysAsLaterPart[trip] != null) days = days.minus(daysAsLaterPart[trip]);
        if (days.isEmpty() && !trips.get(trip).days().isEmpty()) return;
        extend(List.of(new Link(trip, trip, 0, 0, 0, days, "")), days, 0);
    }

    /** Adds the trains that begin with these parts on these days (the first part's), each with all its later parts. */
    private void extend(List<Link> parts, ServiceDays days, int dayShift) {
        Link last = parts.getLast();
        ServiceDays rest = days;
        for (Link next : linksFrom.getOrDefault(last.to(), List.of())) {
            ServiceDays common = days.intersect(next.days(), dayShift);
            if (common.isEmpty()) continue;
            if (parts.size() == MAX_PARTS || next.keptStops() <= last.joinStop() + 1) {
                // Not joined here, but the later part must still run on these days
                extend(List.of(new Link(next.to(), next.to(), 0, 0, 0, common, "")),
                        common.movedLater(dayShift + next.dayShift()), 0);
                continue;
            }
            rest = rest.minus(common);
            List<Link> longer = Stream.concat(parts.stream(), Stream.of(next)).toList();
            extend(longer, common, dayShift + next.dayShift());
        }
        if (!rest.isEmpty() || days.isEmpty()) result.add(train(parts, rest));
    }

    private Trip train(List<Link> parts, ServiceDays days) {
        Trip first = trips.get(parts.getFirst().to());
        if (parts.size() == 1) {
            if (days == first.days()) return first;
            return first.withDays(days, first.ownDays().intersect(days, 0));
        }
        List<Integer> dayShifts = new ArrayList<>();
        int dayShift = 0;
        for (Link part : parts) {
            dayShift += part.dayShift();
            dayShifts.add(dayShift);
        }
        DataQuality quality = parts.stream().map(part -> trips.get(part.to()).quality())
                .reduce(DataQuality::lessExact).orElseThrow();
        int minRunningDays = parts.stream().mapToInt(part -> trips.get(part.to()).minRunningDays()).min().orElseThrow();
        String tripId = parts.stream().map(part -> trips.get(part.to()).tripId())
                .collect(Collectors.joining(PART_SEPARATOR));
        int index = joinedTrips.add(tripId, info(parts, dayShifts), first.routeName(), null,
                quality.bits(first.isTheoretical()), days);
        addStops(index, parts, dayShifts);
        return new Trip(joinedTrips, index, minRunningDays);
    }

    /** The part's last stop, or, where the next part takes over, that one, which comes from there. */
    private int endOf(List<Link> parts, int part) {
        return (part + 1 < parts.size() ? parts.get(part + 1).keptStops() : trips.get(parts.get(part).to()).stopCount())
                - 1;
    }

    private TripInfo info(List<Link> parts, List<Integer> dayShifts) {
        List<JoinedTrainInfo.Part> infos = new ArrayList<>();
        for (int i = 0; i < parts.size(); i++) {
            Trip trip = trips.get(parts.get(i).to());
            int end = endOf(parts, i);
            infos.add(new JoinedTrainInfo.Part(trip.info(), ThroughTrainLinks.numberOf(trip),
                    network.station(trip.station(end)).getName(), later(trip.arrivalSeconds(end), dayShifts.get(i))));
        }
        return JoinedTrainInfo.of(infos);
    }

    private void addStops(int joined, List<Link> parts, List<Integer> dayShifts) {
        List<String> legRouteNames = new ArrayList<>();
        // Where a part takes over, the train arrives as the part before does
        int arrival = TimetableStore.NO_LEG;
        for (int i = 0; i < parts.size(); i++) {
            Link part = parts.get(i);
            Trip trip = trips.get(part.to());
            int dayShift = dayShifts.get(i);
            for (int stop = part.joinStop(); stop < endOf(parts, i); stop++) {
                boolean atCut = stop == part.joinStop() && i > 0;
                joinedTrips.addStop(trip.station(stop), arrival,
                        later(trip.departureSeconds(stop), dayShift),
                        atCut ? accessAtCut(trips.get(parts.get(i - 1).to()), part.keptStops() - 1, trip, stop)
                                : trip.access(stop));
                arrival = later(trip.arrivalSeconds(stop + 1), dayShift);
                legRouteNames.add(trip.routeName());
            }
        }
        Trip last = trips.get(parts.getLast().to());
        joinedTrips.addStop(last.lastStation(), arrival, TimetableStore.NO_LEG, last.access(last.stopCount() - 1));
        joinedTrips.setLegRouteNames(joined, legRouteNames);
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
