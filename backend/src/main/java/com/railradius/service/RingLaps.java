package com.railradius.service;

import com.railradius.model.Station;
import com.railradius.service.MergedTrips.Trip;
import com.railradius.util.GtfsTime;
import lombok.extern.slf4j.Slf4j;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * Ring lines whose feed ends each lap at one station and starts the next one there, as a new trip (#397): Berlin's S41
 * and S42 at Beusselstraße, Tokyo's Yamanote at Osaki. Without its block, nothing says which trip the train runs on as,
 * so a ride past that station went the other way round. A lap now goes on with a copy of the next one's stops, up to
 * half way round; further on, the other way is shorter. Nobody boards in the copy: who is there boards the next lap,
 * which has the same ride, so it is offered once. The next lap leaves within {@link #MAX_STOP_MINUTES}, goes the same
 * way round on the same line, and is only one lap's on a day, the first to arrive: a train goes on as one other. On the
 * days a lap has no next one it stays as it was.
 */
@Slf4j
final class RingLaps {

    // Berlin's next lap leaves within a minute, Tokyo's and Osaka's mostly within three; later it may be another train
    private static final int MAX_STOP_MINUTES = 3;
    // 4π × area / length² of the stations' polygon: 1 for a circle, 0.73 to 0.85 for Tokyo's, Osaka's and Berlin's
    // rings, none for a line out and back, and 0.33 for Glasgow's Cathcart Circle, whose trains turn back at Central
    private static final double MIN_ROUNDNESS = 0.5;
    // A ring has three stations at least, the first one twice
    private static final int MIN_STOPS = 4;

    private record Next(Trip lap, int waitSeconds, int dayShift) {}

    private final RailNetwork network;
    // The laps by the station where they begin and end
    private final Map<Integer, List<Trip>> laps;
    // By next lap the days, its own, on which an earlier one goes on into it
    private final Map<Trip, ServiceDays> taken = new IdentityHashMap<>();
    private final TripColumns extended = new TripColumns();
    private int extendedCount;

    private RingLaps(List<Trip> trips, RailNetwork network) {
        this.network = network;
        this.laps = trips.parallelStream().filter(this::isLap).collect(Collectors.groupingBy(lap -> lap.station(0)));
    }

    /** The trips with each lap of a ring going on into the next one, in the place of the lap. */
    static List<Trip> continued(List<Trip> trips, RailNetwork network) {
        RingLaps rings = new RingLaps(trips, network);
        Map<Trip, List<Trip>> goingOn = new IdentityHashMap<>();
        // The first to arrive takes the first to leave, as trains at one platform do
        rings.laps.values().forEach(atStation -> atStation.stream()
                .sorted(Comparator.comparingInt(Trip::lastArrivalSeconds).thenComparing(Trip::tripId))
                .forEach(lap -> goingOn.put(lap, rings.withNextLaps(lap))));
        if (rings.extendedCount > 0) {
            log.info("Ring lines: {} laps go on into the next one", rings.extendedCount);
        }
        return trips.stream().flatMap(trip -> goingOn.getOrDefault(trip, List.of(trip)).stream()).toList();
    }

    /** Whether it ends where it began, after calling once at each station of a ring. */
    private boolean isLap(Trip trip) {
        if (trip.stopCount() < MIN_STOPS || trip.station(0) != trip.lastStation()
                || trip.columns().hasSeveralLines(trip.index())) {
            return false;
        }
        Set<Integer> called = new HashSet<>();
        for (int stop = 1; stop < trip.stopCount(); stop++) {
            if (!called.add(trip.station(stop))) return false;
        }
        return roundness(trip) >= MIN_ROUNDNESS;
    }

    private double roundness(Trip trip) {
        double degreesPerLongitude = Math.cos(Math.toRadians(network.station(trip.station(0)).getLatitude()));
        double twiceArea = 0;
        double length = 0;
        for (int stop = 0; stop + 1 < trip.stopCount(); stop++) {
            Station from = network.station(trip.station(stop));
            Station to = network.station(trip.station(stop + 1));
            double x = from.getLongitude() * degreesPerLongitude;
            double toX = to.getLongitude() * degreesPerLongitude;
            twiceArea += x * to.getLatitude() - toX * from.getLatitude();
            length += Math.hypot(toX - x, to.getLatitude() - from.getLatitude());
        }
        // Stations without coordinates make NaN, which is under any limit
        return 2 * Math.PI * Math.abs(twiceArea) / (length * length);
    }

    /** The lap once for each next one, on the days both run, and as it was on the days none does. */
    private List<Trip> withNextLaps(Trip lap) {
        List<Trip> result = new ArrayList<>();
        ServiceDays rest = lap.days();
        for (Next next : nextLaps(lap)) {
            ServiceDays claimed = taken.get(next.lap());
            ServiceDays free = claimed == null ? next.lap().days() : next.lap().days().minus(claimed);
            ServiceDays common = rest.intersect(free, next.dayShift());
            int copied = copiedStops(lap, next.lap());
            if (common.isEmpty() || copied == 0) continue;
            Trip longer = extended(lap, next, copied, common);
            // A single trip the engine can't take would stop every search
            if (TripLimits.problemOf(longer).isPresent()) continue;
            result.add(longer);
            extendedCount++;
            taken.merge(next.lap(), common.movedLater(next.dayShift()), ServiceDays::union);
            rest = rest.minus(common);
        }
        if (result.isEmpty()) return List.of(lap);
        if (!rest.isEmpty()) result.add(lap.withDays(rest, lap.ownDays().intersect(rest, 0)));
        return result;
    }

    /** The laps of its line that leave where it ends soon after it arrives, the first to leave first. */
    private List<Next> nextLaps(Trip lap) {
        int arrival = lap.lastArrivalSeconds();
        return laps.get(lap.station(0)).stream()
                .filter(other -> other != lap && Objects.equals(other.routeName(), lap.routeName())
                        && other.isTheoretical() == lap.isTheoretical())
                .map(other -> new Next(other, GtfsTime.waitSeconds(arrival, other.departureSeconds(0)),
                        GtfsTime.daysToDeparture(arrival, other.departureSeconds(0))))
                .filter(next -> next.waitSeconds() <= MAX_STOP_MINUTES * GtfsTime.SECONDS_PER_MINUTE
                        && next.dayShift() >= 0)
                .sorted(Comparator.comparingInt(Next::waitSeconds).thenComparing(next -> next.lap().tripId()))
                .toList();
    }

    /**
     * How many of the next lap's stops after its first the lap goes on with: those up to half way round, while they are
     * the ring's in the same order, and no further than the last one where passengers may leave.
     */
    private static int copiedStops(Trip lap, Trip next) {
        int halfLapSeconds = (lap.lastArrivalSeconds() - lap.departureSeconds(0)) / 2;
        int copied = 0;
        for (int stop = 1; stop < Math.min(lap.stopCount(), next.stopCount()) - 1; stop++) {
            if (next.station(stop) != lap.station(stop)
                    || next.arrivalSeconds(stop) - next.departureSeconds(0) > halfLapSeconds) {
                break;
            }
            if (StopAccess.mayAlight(next.access(stop))) copied = stop;
        }
        return copied;
    }

    /** The lap, its arrival where it ends joined with the next one's departure there, and the copied stops. */
    private Trip extended(Trip lap, Next next, int copied, ServiceDays days) {
        Trip onward = next.lap();
        int shiftSeconds = next.dayShift() * GtfsTime.SECONDS_PER_DAY;
        String tripId = lap.tripId() + ThroughTrains.PART_SEPARATOR + onward.tripId();
        byte quality = DataQuality.lessExact(lap.quality(), onward.quality()).in(lap.qualityBits());
        int index = extended.add(tripId, info(lap), lap.routeName(), null, quality, days);
        int cut = lap.stopCount() - 1;
        for (int stop = 0; stop < cut; stop++) {
            extended.addStop(lap.station(stop), lap.arrivalSeconds(stop), lap.departureSeconds(stop), lap.access(stop));
        }
        extended.addStop(lap.station(cut), lap.arrivalSeconds(cut), onward.departureSeconds(0) + shiftSeconds,
                (byte) (lap.access(cut) | StopAccess.NO_BOARDING));
        for (int stop = 1; stop <= copied; stop++) {
            int departure = stop < copied ? onward.departureSeconds(stop) + shiftSeconds : TimetableStore.NO_LEG;
            extended.addStop(onward.station(stop), onward.arrivalSeconds(stop) + shiftSeconds, departure,
                    (byte) (onward.access(stop) | StopAccess.NO_BOARDING));
        }
        return new Trip(extended, index, Math.min(lap.minRunningDays(), onward.minRunningDays()));
    }

    /** The lap's own: a ride before its end reads the same on either trip that has it, and names the train boarded. */
    private TripInfo info(Trip lap) {
        TripInfo info = lap.info();
        if (info.headsign() != null) return info;
        // Without a direction a ride shows where its train ends, which the copy would move
        return new TripInfo(info.trainNumber(), network.station(lap.lastStation()).getName(), info.operator(),
                info.earlier());
    }
}
