package com.railradius.service;

import com.railradius.dto.JourneyLeg;
import com.railradius.dto.ReachableStation;
import com.railradius.dto.ReachableStationSummary;
import com.railradius.model.Station;
import com.railradius.util.GtfsTime;
import org.springframework.stereotype.Component;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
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

    /** Empty if the destination station is unknown. */
    public Optional<ReachableStation> toReachableStation(CompactResult result, String stopId) {
        if (result.served().station(stopId) == null) return Optional.empty();
        return toReachableStation(result.served(), stopId, result.journey(stopId));
    }

    /** The journey to stopId on the graph whose store it was built from; empty if the station is unknown. */
    Optional<ReachableStation> toReachableStation(ServedGraph graph, String stopId, CompactResult.Journey journey) {
        Station station = graph.station(stopId);
        if (station == null) return Optional.empty();
        CompactResult.RideList rideList = journey.rideList();
        List<CompactResult.Ride> rides = rideList.rides();
        ServiceDays runningDays = rideList.runningDays();
        List<JourneyRunningDays.RideDays> rideDays = rideList.rideDays();
        List<String> path = CompactResult.stationIds(graph.lines(), journey.startId(), rides);
        // The journey runs on the days its first train leaves on
        int dayOffset = rides.isEmpty() ? 0
                : departureDayOffset(graph, rides.getFirst(), rideDays.getFirst().days());
        return Optional.of(stationBuilder(station, stopId)
                .transfers(Math.max(0, rides.size() - 1))
                .totalDuration(GtfsTime.formatDuration(journey.durationMinutes()))
                .totalDurationMinutes(journey.durationMinutes())
                .path(path)
                .pathNames(path.stream().map(id -> stationName(graph, id)).toList())
                .legs(buildLegs(graph, rides, rideDays))
                .runningDays(JourneyRunningDays.describe(runningDays, dayOffset).orElse(null))
                .hasCommonDay(!runningDays.isEmpty())
                .roundTripStation(roundTripStation(path).map(id -> stationName(graph, id)).orElse(null))
                .build());
    }

    private static ReachableStation.ReachableStationBuilder stationBuilder(Station station, String stopId) {
        return ReachableStation.builder()
                .stopId(stopId)
                .stopName(station.getName())
                .country(station.getCountry())
                .latitude(station.getLatitude())
                .longitude(station.getLongitude());
    }

    /**
     * The network reach journey to stopId (#281): its lines as TRAIN legs and the stations where it changes as TRANSFER
     * legs, without times or days. Empty if the destination station is unknown.
     */
    public Optional<ReachableStation> toNetworkStation(CompactResult result, String stopId) {
        ServedGraph graph = result.served();
        Station station = graph.station(stopId);
        if (station == null) return Optional.empty();
        List<CompactResult.Ride> rides = result.rides(stopId);
        List<String> path = CompactResult.stationIds(graph.lines(), result.startId(), rides);
        List<JourneyLeg> legs = new ArrayList<>();
        int pathIndex = 0;
        for (CompactResult.Ride ride : rides) {
            pathIndex += stopsRidden(ride);
            if (!legs.isEmpty()) legs.add(changeLeg(graph, stopId(graph, ride.boardEvent())).build());
            legs.add(lineLeg(graph, ride.trip(), stopId(graph, ride.boardEvent()), stopId(graph, ride.alightEvent()))
                    .untimed(graph.lines().isUntimed(ride.trip()) ? Boolean.TRUE : null)
                    .toPathIndex(pathIndex)
                    .build());
        }
        return Optional.of(stationBuilder(station, stopId)
                .transfers(Math.max(0, rides.size() - 1))
                .path(path)
                .pathNames(path.stream().map(id -> stationName(graph, id)).toList())
                .legs(legs)
                .build());
    }

    /**
     * The station and the path's transfers, and in a mode with times its duration, without the journey.
     */
    ReachableStationSummary toSummary(Station station, CompactResult.PathSummary path, NetworkMode mode) {
        ReachableStationSummary.ReachableStationSummaryBuilder summary = ReachableStationSummary.builder()
                .stopId(station.getId())
                .stopName(station.getName())
                .country(station.getCountry())
                .latitude(station.getLatitude())
                .longitude(station.getLongitude())
                .transfers(path.transfers())
                .untimed(path.untimed() ? Boolean.TRUE : null);
        if (!mode.hasTimes()) return summary.build();
        Frequency frequency = path.frequency();
        return summary
                .totalDurationMinutes(path.durationMinutes())
                .estimatedOnly(path.estimated() ? Boolean.TRUE : null)
                .days(frequency.isCounted() ? frequency.days() : null)
                .departures(frequency.isCounted() ? frequency.departures() : null)
                .coveredDays(frequency.endsEarly() ? frequency.coveredDays() : null)
                .build();
    }

    /**
     * One TRAIN leg per ride and a TRANSFER leg between rides, so the legs show the changes the search counted: the
     * load alone joins the parts of a train a feed cuts ({@link ThroughTrains}). rideDays has one entry per ride.
     */
    private static List<JourneyLeg> buildLegs(ServedGraph graph, List<CompactResult.Ride> rides,
                                              List<JourneyRunningDays.RideDays> rideDays) {
        TimetableStore store = graph.store();
        List<JourneyLeg> legs = new ArrayList<>();
        int pathIndex = 0;
        for (int i = 0; i < rides.size(); i++) {
            pathIndex += stopsRidden(rides.get(i));
            CompactResult.Ride ride = rides.get(i);
            ServiceDays days = rideDays.get(i).days();
            int arrivalSeconds = store.arrivalSeconds(ride.alightEvent());
            int rideMinutes = GtfsTime.diffMinutes(store.departureSeconds(ride.boardEvent()), arrivalSeconds);
            legs.add(trainLeg(graph, ride, serviceEpochDay(days), rideMinutes)
                    .runningDays(JourneyRunningDays.describe(days, departureDayOffset(graph, ride, days)).orElse(null))
                    .breaksCommonDay(rideDays.get(i).breaksCommonDay())
                    .daysEstimated(store.isEstimated(ride.trip()) ? Boolean.TRUE : null)
                    .toPathIndex(pathIndex)
                    .build());

            if (i + 1 < rides.size()) {
                int transferMinutes = GtfsTime.waitMinutes(
                        arrivalSeconds, store.departureSeconds(rides.get(i + 1).boardEvent()));
                legs.add(changeLeg(graph, stopId(graph, ride.alightEvent()))
                        .duration(GtfsTime.formatDuration(transferMinutes))
                        .durationMinutes(transferMinutes)
                        .build());
            }
        }
        return legs;
    }

    /** How many places a ride adds to the path: one per stop after the one where it is boarded. */
    private static int stopsRidden(CompactResult.Ride ride) {
        return ride.alightEvent() - ride.boardEvent();
    }

    /** The service day whose clocks set a ride's local times (#242): its first day from today on, else today. */
    private static int serviceEpochDay(ServiceDays days) {
        int first = days.nextEpochDay(0);
        return first != ServiceDays.NO_DAY ? first : (int) LocalDate.now(GtfsTime.REFERENCE_ZONE).toEpochDay();
    }

    /** How many days after its service day a ride leaves, by the clocks where it leaves. */
    private static int departureDayOffset(ServedGraph graph, CompactResult.Ride first, ServiceDays days) {
        int localSeconds = localSeconds(graph, stopId(graph, first.boardEvent()),
                graph.store().departureSeconds(first.boardEvent()), serviceEpochDay(days));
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

    private static JourneyLeg.JourneyLegBuilder trainLeg(ServedGraph graph, CompactResult.Ride ride,
                                                         int serviceEpochDay, int rideMinutes) {
        TimetableStore store = graph.store();
        int departureSeconds = store.departureSeconds(ride.boardEvent());
        int arrivalSeconds = store.arrivalSeconds(ride.alightEvent());
        String fromStopId = stopId(graph, ride.boardEvent());
        String toStopId = stopId(graph, ride.alightEvent());
        String headsign = graph.tripInfo(ride.trip())
                .map(info -> info.headsignUntil(arrivalSeconds))
                .orElseGet(() -> lastStationName(graph, ride.trip()));
        return lineLeg(graph, ride.trip(), fromStopId, toStopId)
                .headsign(headsign)
                .departureTime(clockTime(localSeconds(graph, fromStopId, departureSeconds, serviceEpochDay)))
                .arrivalTime(clockTime(localSeconds(graph, toStopId, arrivalSeconds, serviceEpochDay)))
                .duration(GtfsTime.formatDuration(rideMinutes))
                .durationMinutes(rideMinutes);
    }

    /** A TRAIN leg's line and stations: what a network reach leg shows, and a timed one adds its times to. */
    private static JourneyLeg.JourneyLegBuilder lineLeg(ServedGraph graph, int trip, String fromStopId,
                                                        String toStopId) {
        Optional<TripInfo> tripInfo = graph.tripInfo(trip);
        return JourneyLeg.builder()
                .type(LEG_TRAIN)
                .trainName(graph.lines().routeName(trip).orElse(null))
                .trainNumber(tripInfo.map(TripInfo::trainNumber).orElse(null))
                .headsign(tripInfo.map(TripInfo::headsign).orElseGet(() -> lastStationName(graph, trip)))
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
