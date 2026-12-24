package com.railradius.service;

import com.railradius.model.Connection;
import com.railradius.service.MergedTrips.Trip;
import com.railradius.service.ThroughTrainLinks.Link;
import com.railradius.service.ThroughTrainLinks.SeatPair;
import com.railradius.util.GtfsTime;

import java.io.ByteArrayOutputStream;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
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
    private final List<List<Link>> linksFrom;
    private final ServiceDays[] daysAsLaterPart;
    private final List<Trip> result = new ArrayList<>();

    private ThroughTrains(List<Trip> trips, RailNetwork network) {
        this.network = network;
        this.trips = trips;
        this.linksFrom = IntStream.range(0, trips.size()).<List<Link>>mapToObj(i -> new ArrayList<>()).toList();
        this.daysAsLaterPart = new ServiceDays[trips.size()];
    }

    /** The trips with cut trains joined, each joined trip where its first part was; adds the joined trips' infos. */
    static List<Trip> joined(Collection<Trip> trips, List<SeatPair> seatPairs, RailNetwork network) {
        ThroughTrains through = new ThroughTrains(List.copyOf(trips), network);
        ThroughTrainLinks.find(through.trips, seatPairs, network).forEach(through::addLink);
        for (int trip = 0; trip < through.trips.size(); trip++) through.addTrainsStartingWith(trip);
        return through.result;
    }

    private void addLink(Link link) {
        linksFrom.get(link.from()).add(link);
        ServiceDays days = link.days().movedLater(link.dayShift());
        ServiceDays known = daysAsLaterPart[link.to()];
        daysAsLaterPart[link.to()] = known == null ? days : known.union(days);
    }

    private void addTrainsStartingWith(int trip) {
        ServiceDays days = trips.get(trip).days();
        if (daysAsLaterPart[trip] != null) days = days.minus(daysAsLaterPart[trip]);
        if (days.isEmpty() && !trips.get(trip).days().isEmpty()) return;
        extend(List.of(new Link(trip, trip, 0, 0, 0, days, "")), days, 0);
    }

    /** Adds the trains that begin with these parts on these days (the first part's), each with all its later parts. */
    private void extend(List<Link> parts, ServiceDays days, int dayShift) {
        Link last = parts.getLast();
        ServiceDays rest = days;
        for (Link next : linksFrom.get(last.to())) {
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
            return new Trip(first.tripId(), first.stops(), first.stationIndexes(), first.access(),
                    first.legConnections(), days, first.ownDays().intersect(days, 0), first.quality(),
                    first.theoretical(), first.minRunningDays());
        }
        List<String> stops = new ArrayList<>();
        List<Integer> stationIndexes = new ArrayList<>();
        ByteArrayOutputStream access = new ByteArrayOutputStream();
        List<Connection> legs = new ArrayList<>();
        List<JoinedTrainInfo.Part> infos = new ArrayList<>();
        DataQuality quality = first.quality();
        int minRunningDays = first.minRunningDays();
        int dayShift = 0;
        for (int i = 0; i < parts.size(); i++) {
            Link part = parts.get(i);
            Trip trip = trips.get(part.to());
            dayShift += part.dayShift();
            // The stop where the next part takes over comes from there
            int end = i + 1 < parts.size() ? parts.get(i + 1).keptStops() - 1 : trip.stops().size() - 1;
            for (int stop = part.joinStop(); stop < end; stop++) {
                stops.add(trip.stops().get(stop));
                stationIndexes.add(trip.stationIndexes()[stop]);
                access.write(stop == part.joinStop() && i > 0
                        ? accessAtCut(trips.get(parts.get(i - 1).to()), part.keptStops() - 1, trip, stop)
                        : trip.accessAt(stop));
                legs.add(later(trip.legConnections()[stop], dayShift));
            }
            infos.add(new JoinedTrainInfo.Part(network.tripInfo(trip.tripId()),
                    ThroughTrainLinks.numberOf(trip, network), network.getStation(trip.stops().get(end)).getName(),
                    legs.getLast().getArrivalTimeSeconds()));
            quality = DataQuality.lessExact(quality, trip.quality());
            minRunningDays = Math.min(minRunningDays, trip.minRunningDays());
        }
        Trip last = trips.get(parts.getLast().to());
        stops.add(last.stops().getLast());
        stationIndexes.add(last.stationIndexes()[last.stationIndexes().length - 1]);
        access.write(last.accessAt(last.stops().size() - 1));
        String tripId = parts.stream().map(part -> trips.get(part.to()).tripId())
                .collect(Collectors.joining(PART_SEPARATOR));
        network.addTripInfo(tripId, JoinedTrainInfo.of(infos));
        return new Trip(tripId, stops, stationIndexes.stream().mapToInt(Integer::intValue).toArray(),
                access.toByteArray(), legs.toArray(Connection[]::new), days, days, quality, first.theoretical(),
                minRunningDays);
    }

    /** Where a train was cut, passengers leave as the earlier part allows it and board as the later one does. */
    private static byte accessAtCut(Trip earlier, int lastStop, Trip later, int firstStop) {
        return (byte) (earlier.accessAt(lastStop) & StopAccess.NO_ALIGHTING
                | later.accessAt(firstStop) & StopAccess.NO_BOARDING);
    }

    private static Connection later(Connection leg, int days) {
        if (leg == null || days == 0) return leg;
        int seconds = days * GtfsTime.SECONDS_PER_DAY;
        return Connection.builder().tripId(leg.getTripId()).routeName(leg.getRouteName())
                .fromStopId(leg.getFromStopId()).toStopId(leg.getToStopId())
                .departureTimeSeconds(leg.getDepartureTimeSeconds() + seconds)
                .arrivalTimeSeconds(leg.getArrivalTimeSeconds() + seconds).build();
    }
}
