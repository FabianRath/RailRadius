package com.railradius.service;

import com.railradius.dto.JourneyLeg;
import com.railradius.dto.ReachableStation;
import com.railradius.dto.ReachableStationSummary;
import com.railradius.model.Connection;
import com.railradius.model.JourneyPath;
import com.railradius.model.Station;
import com.railradius.util.GtfsTime;
import org.springframework.stereotype.Component;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.stream.Collectors;

/**
 * Turns a search's journey into the API's {@link ReachableStation}, with the rides and transfers as legs, or a path's
 * summary into a {@link ReachableStationSummary}. Stations and trips are looked up in the graph the result was
 * searched on ({@link CompactResult#served}), so a result never mixes the graph from before a load with the new one.
 */
@Component
public class JourneyLegBuilder {

    static final String LEG_TRAIN = "TRAIN";
    private static final String LEG_TRANSFER = "TRANSFER";
    // Rounding in the feeds can put a few seconds between the parts of a train they cut in two
    private static final int SAME_RIDE_MAX_GAP_MINUTES = 1;

    /** Empty if the destination station is unknown. */
    public Optional<ReachableStation> toReachableStation(CompactResult result, String stopId, int transfers) {
        if (result.served().station(stopId) == null) return Optional.empty();
        return toReachableStation(result.served(), stopId, result.journey(stopId, transfers));
    }

    /** The journey to stopId on the graph whose store it was built from; empty if the station is unknown. */
    Optional<ReachableStation> toReachableStation(ServedGraph graph, String stopId, CompactResult.Journey journey) {
        Station station = graph.station(stopId);
        if (station == null) return Optional.empty();
        JourneyPath path = journey.path();
        ServiceDays runningDays = journey.runningDays();
        List<JourneyRunningDays.RideDays> rideDays = journey.rideDays();
        List<Connection> connections = path.getConnections();
        // The journey runs on the days its first train leaves on
        int dayOffset = connections.isEmpty() ? 0
                : departureDayOffset(graph, connections.getFirst(), rideDays.getFirst().days());
        return Optional.of(ReachableStation.builder()
                .stopId(stopId)
                .stopName(station.getName())
                .country(station.getCountry())
                .latitude(station.getLatitude())
                .longitude(station.getLongitude())
                .transfers(path.getTransfers())
                .totalDuration(GtfsTime.formatDuration(path.getTotalDurationMinutes()))
                .totalDurationMinutes(path.getTotalDurationMinutes())
                .path(path.getStationIds())
                .pathNames(path.getStationIds().stream().map(id -> stationName(graph, id)).toList())
                .legs(buildLegs(graph, connections, rideDays))
                .runningDays(JourneyRunningDays.describe(runningDays, dayOffset).orElse(null))
                .hasCommonDay(!runningDays.isEmpty())
                .roundTripStation(roundTripStation(path.getStationIds()).map(id -> stationName(graph, id)).orElse(null))
                .build());
    }

    /**
     * The network reach journey to stopId (#281): its lines as TRAIN legs and the stations where it changes as TRANSFER
     * legs, without times or days. Empty if the destination station is unknown.
     */
    public Optional<ReachableStation> toNetworkStation(CompactResult result, String stopId, int transfers) {
        ServedGraph graph = result.served();
        Station station = graph.station(stopId);
        if (station == null) return Optional.empty();
        List<CompactResult.Ride> rides = result.rides(stopId, transfers);
        List<String> path = CompactResult.stationIds(graph.lines(), result.startId(), rides);
        List<JourneyLeg> legs = new ArrayList<>();
        for (CompactResult.Ride ride : rides) {
            if (!legs.isEmpty()) legs.add(changeLeg(graph, stopId(graph, ride.boardEvent())).build());
            legs.add(lineLeg(graph, ride.trip(), graph.lines().routeName(ride.trip()).orElse(null),
                    stopId(graph, ride.boardEvent()), stopId(graph, ride.alightEvent()))
                    .untimed(graph.lines().isUntimed(ride.trip()) ? Boolean.TRUE : null)
                    .build());
        }
        return Optional.of(ReachableStation.builder()
                .stopId(stopId)
                .stopName(station.getName())
                .country(station.getCountry())
                .latitude(station.getLatitude())
                .longitude(station.getLongitude())
                .transfers(transfers)
                .path(path)
                .pathNames(path.stream().map(id -> stationName(graph, id)).toList())
                .legs(legs)
                .build());
    }

    /**
     * The station and the path's transfers, and in a mode with times its duration, without the journey; empty if the
     * station is unknown.
     */
    public Optional<ReachableStationSummary> toSummary(ServedGraph graph, String stopId,
                                                       CompactResult.PathSummary path, NetworkMode mode) {
        Station station = graph.station(stopId);
        if (station == null) return Optional.empty();
        ReachableStationSummary.ReachableStationSummaryBuilder summary = ReachableStationSummary.builder()
                .stopId(stopId)
                .stopName(station.getName())
                .country(station.getCountry())
                .latitude(station.getLatitude())
                .longitude(station.getLongitude())
                .transfers(path.transfers())
                .untimed(path.untimed() ? Boolean.TRUE : null);
        if (!mode.hasTimes()) return Optional.of(summary.build());
        return Optional.of(summary
                .totalDuration(GtfsTime.formatDuration(path.durationMinutes()))
                .totalDurationMinutes(path.durationMinutes())
                .estimatedOnly(path.estimated() ? Boolean.TRUE : null)
                .build());
    }

    /**
     * One TRAIN leg per ride and a TRANSFER leg between rides. Consecutive connections are one ride if they
     * share the trip, or the route name with no gap (the same train split across trip_id variants). rideDays has one
     * entry per ride of the journey, in order.
     */
    private static List<JourneyLeg> buildLegs(ServedGraph graph, List<Connection> connections,
                                              List<JourneyRunningDays.RideDays> rideDays) {
        List<JourneyLeg> legs = new ArrayList<>();
        int[] rideOf = rideIndexes(connections);
        int rideStart = 0;
        while (rideStart < connections.size()) {
            int rideEnd = rideStart + 1;
            while (rideEnd < connections.size()
                    && isSameRide(graph, connections.get(rideEnd - 1), connections.get(rideEnd))) {
                rideEnd++;
            }
            Connection last = connections.get(rideEnd - 1);
            Connection first = connections.get(rideStart);
            // A leg joining several rides of one train runs on the first ride's days
            ServiceDays days = rideDays.get(rideOf[rideStart]).days();
            legs.add(trainLeg(graph, first, last, serviceEpochDay(days))
                    .runningDays(JourneyRunningDays.describe(days, departureDayOffset(graph, first, days)).orElse(null))
                    .breaksCommonDay(breaksCommonDay(rideDays, rideOf[rideStart], rideOf[rideEnd - 1]))
                    .daysEstimated(daysEstimated(graph, connections.subList(rideStart, rideEnd)))
                    .build());

            if (rideEnd < connections.size()) {
                int transferMinutes = Math.max(0, GtfsTime.diffMinutes(
                        last.getArrivalTimeSeconds(), connections.get(rideEnd).getDepartureTimeSeconds()));
                legs.add(changeLeg(graph, last.getToStopId())
                        .duration(GtfsTime.formatDuration(transferMinutes))
                        .durationMinutes(transferMinutes)
                        .build());
            }
            rideStart = rideEnd;
        }
        return legs;
    }

    /** Per connection the index of its ride: a ride is one trip from boarding to alighting. */
    private static int[] rideIndexes(List<Connection> connections) {
        int[] rideOf = new int[connections.size()];
        for (int i = 1; i < connections.size(); i++) {
            boolean sameTrip = connections.get(i).getStoreTrip() == connections.get(i - 1).getStoreTrip();
            rideOf[i] = sameTrip ? rideOf[i - 1] : rideOf[i - 1] + 1;
        }
        return rideOf;
    }

    /** The service day whose clocks set a ride's local times (#242): its first day from today on, else today. */
    private static int serviceEpochDay(ServiceDays days) {
        return days.epochDays().findFirst()
                .orElse((int) LocalDate.now(FeedClock.REFERENCE_ZONE).toEpochDay());
    }

    /** How many days after its service day a ride leaves, by the clocks where it leaves. */
    private static int departureDayOffset(ServedGraph graph, Connection first, ServiceDays days) {
        int localSeconds = localSeconds(graph, first.getFromStopId(), first.getDepartureTimeSeconds(),
                serviceEpochDay(days));
        return Math.floorDiv(localSeconds, GtfsTime.SECONDS_PER_DAY);
    }

    /** A store time at a station as its clocks show it on that service day. */
    private static int localSeconds(ServedGraph graph, String stopId, int referenceSeconds, int serviceEpochDay) {
        Station s = graph.station(stopId);
        return LocalTimes.localSeconds(s != null ? s.getTimeZone() : null, referenceSeconds, serviceEpochDay);
    }

    /** A local time as the API gives it: HH:MM:SS, past 24 h on a later day, a day later on an earlier one. */
    private static String clockTime(int localSeconds) {
        return GtfsTime.format(localSeconds < 0 ? localSeconds + GtfsTime.SECONDS_PER_DAY : localSeconds);
    }

    private static boolean breaksCommonDay(List<JourneyRunningDays.RideDays> rideDays, int firstRide, int lastRide) {
        return rideDays.subList(firstRide, lastRide + 1).stream()
                .anyMatch(JourneyRunningDays.RideDays::breaksCommonDay);
    }

    /** True if a train of the leg has estimated days ({@link DataQuality}, #259); null, left out, if none has. */
    private static Boolean daysEstimated(ServedGraph graph, List<Connection> legConnections) {
        boolean estimated = legConnections.stream()
                .anyMatch(connection -> graph.store().isEstimated(connection.getStoreTrip()));
        return estimated ? Boolean.TRUE : null;
    }

    private static JourneyLeg.JourneyLegBuilder trainLeg(ServedGraph graph, Connection first, Connection last,
                                                         int serviceEpochDay) {
        int rideMinutes = GtfsTime.diffMinutes(first.getDepartureTimeSeconds(), last.getArrivalTimeSeconds());
        String headsign = graph.tripInfo(first.getStoreTrip())
                .map(info -> info.headsignUntil(last.getArrivalTimeSeconds()))
                .orElseGet(() -> lastStationName(graph, first.getStoreTrip()));
        return lineLeg(graph, first.getStoreTrip(), first.getRouteName(), first.getFromStopId(), last.getToStopId())
                .headsign(headsign)
                .departureTime(clockTime(localSeconds(graph, first.getFromStopId(),
                        first.getDepartureTimeSeconds(), serviceEpochDay)))
                .arrivalTime(clockTime(localSeconds(graph, last.getToStopId(),
                        last.getArrivalTimeSeconds(), serviceEpochDay)))
                .duration(GtfsTime.formatDuration(rideMinutes))
                .durationMinutes(rideMinutes);
    }

    /** A TRAIN leg's line and stations: what a network reach leg shows, and a timed one adds its times to. */
    private static JourneyLeg.JourneyLegBuilder lineLeg(ServedGraph graph, int storeTrip, String routeName,
                                                        String fromStopId, String toStopId) {
        Optional<TripInfo> tripInfo = graph.tripInfo(storeTrip);
        return JourneyLeg.builder()
                .type(LEG_TRAIN)
                .trainName(routeName)
                .trainNumber(tripInfo.map(TripInfo::trainNumber).orElse(null))
                .headsign(tripInfo.map(TripInfo::headsign).orElseGet(() -> lastStationName(graph, storeTrip)))
                .operator(tripInfo.map(TripInfo::operator).orElse(null))
                .fromStation(stationName(graph, fromStopId))
                .toStation(stationName(graph, toStopId))
                .fromStopId(fromStopId)
                .toStopId(toStopId)
                .fromCountry(stationCountry(graph, fromStopId))
                .toCountry(stationCountry(graph, toStopId));
    }

    /** Where the train ends: its direction where the feed names none. */
    private static String lastStationName(ServedGraph graph, int trip) {
        return stationName(graph, stopId(graph, graph.lines().endEvent(trip) - 1));
    }

    /** A TRANSFER leg at the station, without its wait. */
    private static JourneyLeg.JourneyLegBuilder changeLeg(ServedGraph graph, String stopId) {
        String name = stationName(graph, stopId);
        String country = stationCountry(graph, stopId);
        return JourneyLeg.builder()
                .type(LEG_TRANSFER)
                .fromStation(name)
                .toStation(name)
                .fromStopId(stopId)
                .toStopId(stopId)
                .fromCountry(country)
                .toCountry(country);
    }

    private static String stopId(ServedGraph graph, int event) {
        return graph.lines().stationId(graph.lines().station(event));
    }

    /**
     * Whether both connections are on one train: of one trip, or of two parts a feed cuts a train into. Those have one
     * name and number; the name alone is also that of the next train of a line or a brand ("RER B", "Eurostar").
     */
    private static boolean isSameRide(ServedGraph graph, Connection prev, Connection next) {
        if (prev.getTripId().equals(next.getTripId())) return true;
        boolean sameTrain = Objects.equals(prev.getRouteName(), next.getRouteName())
                && isSameNumber(graph, prev, next);
        return sameTrain && GtfsTime.diffMinutes(prev.getArrivalTimeSeconds(), next.getDepartureTimeSeconds())
                <= SAME_RIDE_MAX_GAP_MINUTES;
    }

    private static boolean isSameNumber(ServedGraph graph, Connection prev, Connection next) {
        Optional<String> number = graph.tripInfo(prev.getStoreTrip()).map(TripInfo::trainNumber);
        return number.isPresent()
                && number.equals(graph.tripInfo(next.getStoreTrip()).map(TripInfo::trainNumber));
    }

    /**
     * The first station the path passes more than once (F24). The outermost one, so for a ride out and back on the
     * same line it is where the loop starts, not a stop on the way.
     */
    private static Optional<String> roundTripStation(List<String> stationIds) {
        Map<String, Long> visits = stationIds.stream().collect(Collectors.groupingBy(id -> id, Collectors.counting()));
        return stationIds.stream().filter(id -> visits.get(id) > 1).findFirst();
    }

    /** Falls back to the raw stop ID when the station is unknown (see F2). */
    private static String stationName(ServedGraph graph, String stopId) {
        Station s = graph.station(stopId);
        return s != null ? s.getName() : stopId;
    }

    private static String stationCountry(ServedGraph graph, String stopId) {
        Station s = graph.station(stopId);
        return s != null ? s.getCountry() : null;
    }
}
