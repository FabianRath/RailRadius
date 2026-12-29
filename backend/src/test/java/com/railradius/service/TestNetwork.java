package com.railradius.service;

import com.railradius.model.Connection;
import com.railradius.model.Station;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import java.util.stream.Stream;

/**
 * A network built trip by trip, each trip as the only one of a feed of its own, for tests that need no feed files;
 * and what tests ask any network, by the IDs of its stops and trips.
 */
final class TestNetwork {

    /** The access of a trip whose every stop is open to passengers. */
    static final byte[] ALL_OPEN = {};

    private record AddedTrip(List<String> stops, byte[] access, TripInfo info, String serviceId, DataQuality quality,
                             List<Connection> connections) {}

    private final RailNetwork network = new RailNetwork();
    private final Map<String, ServiceDays> services = new HashMap<>();
    private final Map<String, AddedTrip> added = new LinkedHashMap<>();

    static TestNetwork of(Station... stations) {
        TestNetwork network = new TestNetwork();
        for (Station station : stations) network.addStationIfAbsent(station);
        return network;
    }

    int addStationIfAbsent(Station station) {
        return network.addStationIfAbsent(station);
    }

    void addServices(Map<String, ServiceDays> serviceDaysById) {
        services.putAll(serviceDaysById);
    }

    /** A trip whose every stop is open to passengers. */
    void addTrip(String tripId, List<String> stops, TripInfo info, String serviceId, DataQuality quality) {
        addTrip(tripId, stops, ALL_OPEN, info, serviceId, quality);
    }

    /** access may be empty for a trip open everywhere; a trip without a known service runs every day. */
    void addTrip(String tripId, List<String> stops, byte[] access, TripInfo info, String serviceId,
                 DataQuality quality) {
        added.put(tripId, new AddedTrip(stops, access.length == 0 ? new byte[stops.size()] : access, info, serviceId,
                quality, new ArrayList<>()));
    }

    /** One leg of an added trip, on the route R. */
    void addLeg(String tripId, String from, String to, int departureSeconds, int arrivalSeconds) {
        addConnection(Connection.builder().tripId(tripId).routeName("R").fromStopId(from).toStopId(to)
                .departureTimeSeconds(departureSeconds).arrivalTimeSeconds(arrivalSeconds).build());
    }

    /** One leg of an added trip. */
    void addConnection(Connection connection) {
        added.get(connection.getTripId()).connections().add(connection);
    }

    /** The network with all that was added so far. */
    RailNetwork built() {
        added.forEach((tripId, trip) -> network.addTrips(feedOf(tripId, trip)));
        added.clear();
        return network;
    }

    TimetableStore store(int todayEpochDay) {
        return store(built(), todayEpochDay);
    }

    private FeedTrips feedOf(String tripId, AddedTrip trip) {
        List<String> stationIds = trip.stops().stream().distinct().toList();
        List<Station> stations = stationIds.stream().map(id -> Optional.ofNullable(network.getStation(id))
                .orElseGet(() -> Station.builder().id(id).name(id).build())).toList();
        TripColumns columns = new TripColumns();
        String routeName = trip.connections().isEmpty() ? null : trip.connections().getFirst().getRouteName();
        columns.add(tripId, trip.info(), routeName, null, trip.quality().bits(false),
                services.getOrDefault(trip.serviceId(), ServiceDays.EVERY_DAY));
        StationEdges edges = new StationEdges();
        Optional<Connection> arriving = Optional.empty();
        List<Connection> left = new ArrayList<>(trip.connections());
        for (int stop = 0; stop < trip.stops().size(); stop++) {
            Optional<Connection> leaving = stop + 1 < trip.stops().size()
                    ? takeLeg(left, trip.stops().get(stop), trip.stops().get(stop + 1)) : Optional.empty();
            int station = stationIds.indexOf(trip.stops().get(stop));
            columns.addStop(station, arriving.map(Connection::getArrivalTimeSeconds).orElse(TimetableStore.NO_LEG),
                    leaving.map(Connection::getDepartureTimeSeconds).orElse(TimetableStore.NO_LEG),
                    trip.access()[stop]);
            if (stop > 0) edges.add(stationIds.indexOf(trip.stops().get(stop - 1)), station);
            arriving = leaving;
        }
        return new FeedTrips(stations, columns, edges, List.of());
    }

    private static Optional<Connection> takeLeg(List<Connection> connections, String from, String to) {
        Optional<Connection> leg = connections.stream()
                .filter(c -> c.getFromStopId().equals(from) && c.getToStopId().equals(to)).findFirst();
        leg.ifPresent(connections::remove);
        return leg;
    }

    static TimetableStore store(RailNetwork network, int todayEpochDay) {
        return store(MergedTrips.of(network, todayEpochDay));
    }

    /** The store of all the trips' days, past ones too. */
    static TimetableStore store(MergedTrips merged) {
        TimetableStoreBuilder.LaidOut laidOut = TimetableStoreBuilder.laidOut(merged);
        return TimetableStore.of(laidOut.parts(), laidOut.regularDeparture());
    }

    /** Every trip of the network's feeds. */
    static Stream<MergedTrips.Trip> trips(RailNetwork network) {
        return network.trips().stream().flatMap(columns -> IntStream.range(0, columns.tripCount())
                .mapToObj(trip -> new MergedTrips.Trip(columns, trip, 0)));
    }

    private static MergedTrips.Trip trip(RailNetwork network, String tripId) {
        return trips(network).filter(trip -> trip.tripId().equals(tripId)).findFirst().orElseThrow();
    }

    static Set<String> tripIds(RailNetwork network) {
        return trips(network).map(MergedTrips.Trip::tripId).collect(Collectors.toSet());
    }

    /** The stations its trips run to from this one without a stop between. */
    static Set<String> neighbors(RailNetwork network, String stopId) {
        StationEdges edges = network.neighbors();
        return IntStream.range(0, edges.size())
                .filter(edge -> network.station(edges.from(edge)).getId().equals(stopId))
                .mapToObj(edge -> network.station(edges.to(edge)).getId()).collect(Collectors.toSet());
    }

    /** None for an unknown trip. */
    static List<String> stopsOnTrip(RailNetwork network, String tripId) {
        return trips(network).filter(trip -> trip.tripId().equals(tripId))
                .flatMap(trip -> IntStream.range(0, trip.stopCount())
                        .mapToObj(stop -> network.station(trip.station(stop)).getId())).toList();
    }

    static ServiceDays serviceDays(RailNetwork network, String tripId) {
        return trip(network, tripId).days();
    }

    static boolean isTheoretical(RailNetwork network, String tripId) {
        return trip(network, tripId).isTheoretical();
    }

    static boolean isPassengerStop(RailNetwork network, String stopId) {
        return new StationCalls(network).isPassengerStop(network.stationNumber(stopId));
    }

    /** The trips' legs from one station to another. */
    static List<Connection> connections(RailNetwork network, String fromId, String toId) {
        return trips(network).flatMap(trip -> IntStream.range(0, trip.stopCount() - 1)
                .filter(leg -> network.station(trip.station(leg)).getId().equals(fromId)
                        && network.station(trip.station(leg + 1)).getId().equals(toId))
                .mapToObj(leg -> Connection.builder().tripId(trip.tripId()).routeName(trip.routeName())
                        .fromStopId(fromId).toStopId(toId).departureTimeSeconds(trip.departureSeconds(leg))
                        .arrivalTimeSeconds(trip.arrivalSeconds(leg + 1)).build())).toList();
    }
}
