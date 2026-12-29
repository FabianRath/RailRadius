package com.railradius.service;

import com.railradius.service.TripInfo.EarlierHeadsign;
import com.railradius.util.StopIds;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Trips as columns: a few arrays instead of objects per trip, stop and connection. A feed's trips are kept so from
 * their parsing to the finished store ({@link #packed}), and so are those the store build makes of them
 * ({@link ThroughTrains}, {@link PassengerStops}).
 * <p>
 * Trip t stops at the stops {@code firstStop(t)} up to {@code endStop(t)}. It arrives at a stop and leaves it at
 * seconds of its service day, {@link TimetableStore#NO_LEG} where it has no leg there: before its first stop and after
 * its last one. Stations are numbers, whose meaning is up to the owner: a feed's own, then the network's
 * ({@link RailNetwork}).
 */
final class TripColumns {

    private static final int INITIAL_CAPACITY = 16;
    private static final int NO_STRING = -1;

    private int tripCount;
    // Trip IDs as UTF-8, one after the other
    private byte[] idBytes = new byte[INITIAL_CAPACITY];
    private int[] idStart = new int[INITIAL_CAPACITY + 1];
    // Each string of the columns below once
    private final List<String> strings = new ArrayList<>();
    private final Map<String, Integer> stringNumbers = new HashMap<>();
    private int[] trainNumber = new int[INITIAL_CAPACITY];
    private int[] headsign = new int[INITIAL_CAPACITY];
    private int[] operator = new int[INITIAL_CAPACITY];
    private int[] routeName = new int[INITIAL_CAPACITY];
    private int[] vehicleRun = new int[INITIAL_CAPACITY];
    // DataQuality.bits
    private byte[] quality = new byte[INITIAL_CAPACITY];
    private final DayPatterns.Builder dayPatterns;
    private int[] dayPattern = new int[INITIAL_CAPACITY];
    // Only joined trains have any (JoinedTrainInfo)
    private final Map<Integer, List<EarlierHeadsign>> earlierHeadsigns = new HashMap<>();
    // Per leg, only of trips joined from several lines
    private final Map<Integer, List<String>> legRouteNames = new HashMap<>();

    private int[] firstStop = new int[INITIAL_CAPACITY + 1];
    private int[] station = new int[INITIAL_CAPACITY];
    private int[] arrival = new int[INITIAL_CAPACITY];
    private int[] departure = new int[INITIAL_CAPACITY];
    private byte[] access = new byte[INITIAL_CAPACITY];

    TripColumns() {
        this(new DayPatterns.Builder());
    }

    private TripColumns(DayPatterns.Builder dayPatterns) {
        this.dayPatterns = dayPatterns;
    }

    /**
     * Adds a trip without stops, which {@link #addStop} gives it, and returns its index.
     *
     * @param vehicleRun the vehicle's run ({@code block_id}) the trip belongs to in its feed, null if not kept
     */
    int add(String tripId, TripInfo info, String routeName, String vehicleRun, byte qualityBits, ServiceDays days) {
        if (tripCount == trainNumber.length) growTrips();
        int trip = tripCount++;
        addId(trip, tripId);
        setInfo(trip, info);
        this.routeName[trip] = numberOf(routeName);
        this.vehicleRun[trip] = numberOf(vehicleRun);
        quality[trip] = qualityBits;
        dayPattern[trip] = dayPatterns.intern(days);
        firstStop[trip + 1] = firstStop[trip];
        return trip;
    }

    /** Adds a stop to the last trip. */
    void addStop(int stationNumber, int arrivalSeconds, int departureSeconds, byte stopAccess) {
        int stop = firstStop[tripCount]++;
        if (stop == station.length) growStops();
        station[stop] = stationNumber;
        arrival[stop] = arrivalSeconds;
        departure[stop] = departureSeconds;
        access[stop] = stopAccess;
    }

    private void setInfo(int trip, TripInfo info) {
        trainNumber[trip] = numberOf(info.trainNumber());
        headsign[trip] = numberOf(info.headsign());
        operator[trip] = numberOf(info.operator());
        if (!info.earlier().isEmpty()) earlierHeadsigns.put(trip, info.earlier());
    }

    /** For a trip whose legs are of several lines: each leg's, in their order. */
    void setLegRouteNames(int trip, List<String> names) {
        legRouteNames.put(trip, names);
    }

    private void addId(int trip, String tripId) {
        byte[] utf8 = tripId.getBytes(StandardCharsets.UTF_8);
        int start = idStart[trip];
        if (start + utf8.length > idBytes.length) {
            idBytes = Arrays.copyOf(idBytes, Math.max(2 * idBytes.length, start + utf8.length));
        }
        System.arraycopy(utf8, 0, idBytes, start, utf8.length);
        idStart[trip + 1] = start + utf8.length;
    }

    private int numberOf(String value) {
        if (value == null) return NO_STRING;
        return stringNumbers.computeIfAbsent(value, k -> {
            strings.add(k);
            return strings.size() - 1;
        });
    }

    private String string(int number) {
        return number == NO_STRING ? null : strings.get(number);
    }

    private void growTrips() {
        int capacity = 2 * tripCount;
        idStart = Arrays.copyOf(idStart, capacity + 1);
        trainNumber = Arrays.copyOf(trainNumber, capacity);
        headsign = Arrays.copyOf(headsign, capacity);
        operator = Arrays.copyOf(operator, capacity);
        routeName = Arrays.copyOf(routeName, capacity);
        vehicleRun = Arrays.copyOf(vehicleRun, capacity);
        quality = Arrays.copyOf(quality, capacity);
        dayPattern = Arrays.copyOf(dayPattern, capacity);
        firstStop = Arrays.copyOf(firstStop, capacity + 1);
    }

    private void growStops() {
        int capacity = 2 * station.length;
        station = Arrays.copyOf(station, capacity);
        arrival = Arrays.copyOf(arrival, capacity);
        departure = Arrays.copyOf(departure, capacity);
        access = Arrays.copyOf(access, capacity);
    }

    /**
     * These trips without spare room, in the given order, which may leave some out, with their stations renumbered.
     * No trip can be added to them. Earlier headsigns and leg route names are not carried over.
     */
    TripColumns packed(int[] order, int[] newStation) {
        TripColumns packed = new TripColumns(dayPatterns);
        packed.tripCount = order.length;
        packed.strings.addAll(strings);
        packed.idStart = new int[order.length + 1];
        packed.firstStop = new int[order.length + 1];
        for (int trip = 0; trip < order.length; trip++) {
            packed.idStart[trip + 1] = packed.idStart[trip] + idStart[order[trip] + 1] - idStart[order[trip]];
            packed.firstStop[trip + 1] = packed.firstStop[trip] + stopCount(order[trip]);
        }
        packed.idBytes = new byte[packed.idStart[order.length]];
        packed.trainNumber = inOrder(trainNumber, order);
        packed.headsign = inOrder(headsign, order);
        packed.operator = inOrder(operator, order);
        packed.routeName = inOrder(routeName, order);
        packed.vehicleRun = inOrder(vehicleRun, order);
        packed.dayPattern = inOrder(dayPattern, order);
        packed.quality = new byte[order.length];
        int stops = packed.firstStop[order.length];
        packed.station = new int[stops];
        packed.arrival = new int[stops];
        packed.departure = new int[stops];
        packed.access = new byte[stops];
        for (int trip = 0; trip < order.length; trip++) {
            int from = order[trip];
            packed.quality[trip] = quality[from];
            System.arraycopy(idBytes, idStart[from], packed.idBytes, packed.idStart[trip],
                    idStart[from + 1] - idStart[from]);
            int first = packed.firstStop[trip];
            int count = stopCount(from);
            System.arraycopy(arrival, firstStop[from], packed.arrival, first, count);
            System.arraycopy(departure, firstStop[from], packed.departure, first, count);
            System.arraycopy(access, firstStop[from], packed.access, first, count);
            for (int stop = 0; stop < count; stop++) {
                packed.station[first + stop] = newStation[station[firstStop[from] + stop]];
            }
        }
        return packed;
    }

    private static int[] inOrder(int[] column, int[] order) {
        int[] ordered = new int[order.length];
        for (int trip = 0; trip < order.length; trip++) ordered[trip] = column[order[trip]];
        return ordered;
    }

    /** Replaces every station by its new number. */
    void renumberStations(int[] newStation) {
        for (int stop = 0; stop < stopCount(); stop++) station[stop] = newStation[station[stop]];
    }

    /** Gives one stop's leaving time and the next one's arrival time another value. */
    void setLeg(int stop, int departureSeconds, int arrivalSeconds) {
        departure[stop] = departureSeconds;
        arrival[stop + 1] = arrivalSeconds;
    }

    int tripCount() {
        return tripCount;
    }

    /** The stops of all trips. */
    int stopCount() {
        return firstStop[tripCount];
    }

    int stopCount(int trip) {
        return firstStop[trip + 1] - firstStop[trip];
    }

    int firstStop(int trip) {
        return firstStop[trip];
    }

    /** One past the trip's last stop. */
    int endStop(int trip) {
        return firstStop[trip + 1];
    }

    /** The trip that has this stop. */
    int tripOf(int stop) {
        int found = Arrays.binarySearch(firstStop, 0, tripCount + 1, stop);
        if (found < 0) return -found - 2;
        // Trips without stops start where the next one does
        while (firstStop[found + 1] == stop) found++;
        return found;
    }

    int station(int stop) {
        return station[stop];
    }

    int arrivalSeconds(int stop) {
        return arrival[stop];
    }

    int departureSeconds(int stop) {
        return departure[stop];
    }

    /** The {@link StopAccess} of a stop. */
    byte access(int stop) {
        return access[stop];
    }

    void copyTimes(int trip, int[] toDepartures, int[] toArrivals, int at) {
        System.arraycopy(departure, firstStop[trip], toDepartures, at, stopCount(trip));
        System.arraycopy(arrival, firstStop[trip], toArrivals, at, stopCount(trip));
    }

    String id(int trip) {
        return new String(idBytes, idStart[trip], idStart[trip + 1] - idStart[trip], StandardCharsets.UTF_8);
    }

    /** The feed of the trips, where all are of one. */
    String source() {
        return StopIds.source(id(0));
    }

    /** The trip with this ID, where the trips are in ID order; negative if there is none. */
    int indexOf(String tripId) {
        int low = 0;
        int high = tripCount - 1;
        while (low <= high) {
            int mid = (low + high) >>> 1;
            int compared = id(mid).compareTo(tripId);
            if (compared == 0) return mid;
            if (compared < 0) low = mid + 1;
            else high = mid - 1;
        }
        return -1;
    }

    TripInfo info(int trip) {
        return new TripInfo(string(trainNumber[trip]), string(headsign[trip]), string(operator[trip]),
                earlierHeadsigns.getOrDefault(trip, List.of()));
    }

    /** Whether the trip goes on under no other train's number on its way ({@link JoinedTrainInfo}). */
    boolean isOneTrain(int trip) {
        return !earlierHeadsigns.containsKey(trip);
    }

    /** The name of the trip's route, null if it has none; of a joined train the first part's. */
    String routeName(int trip) {
        return string(routeName[trip]);
    }

    /** Whether {@link #setLegRouteNames} gave its legs their own. */
    boolean hasSeveralLines(int trip) {
        return legRouteNames.containsKey(trip);
    }

    /** The route name of the trip's leg from its stop {@code leg}, 0 for the first. */
    String legRouteName(int trip, int leg) {
        List<String> names = legRouteNames.get(trip);
        return names == null ? routeName(trip) : names.get(leg);
    }

    /** The names of the lines the trip runs as, each once, in their order; empty if it has none. */
    List<String> lines(int trip) {
        List<String> names = legRouteNames.getOrDefault(trip, Collections.singletonList(routeName(trip)));
        return names.stream().filter(name -> name != null).distinct().toList();
    }

    String vehicleRun(int trip) {
        return string(vehicleRun[trip]);
    }

    /** The trip's {@link DataQuality#bits}. */
    byte qualityBits(int trip) {
        return quality[trip];
    }

    ServiceDays days(int trip) {
        return dayPatterns.days(dayPattern[trip]);
    }

    /** Of what {@link #isAlike} compares. */
    int alikeHash(int trip) {
        int hash = DataQuality.isTheoretical(quality[trip]) ? 1 : 0;
        for (int stop = firstStop[trip]; stop < firstStop[trip + 1]; stop++) {
            hash = 31 * (31 * (31 * hash + station[stop]) + arrival[stop]) + departure[stop];
        }
        return hash ^ hash >>> Short.SIZE;
    }

    /**
     * Whether the trip has the same stations, access and times as the other one, and both or neither are only for the
     * theoretical mode ({@link NetworkMode}).
     */
    boolean isAlike(int trip, TripColumns other, int otherTrip) {
        int from = firstStop[trip];
        int to = firstStop[trip + 1];
        int otherFrom = other.firstStop[otherTrip];
        int otherTo = other.firstStop[otherTrip + 1];
        return Arrays.equals(station, from, to, other.station, otherFrom, otherTo)
                && Arrays.equals(departure, from, to, other.departure, otherFrom, otherTo)
                && Arrays.equals(arrival, from, to, other.arrival, otherFrom, otherTo)
                && Arrays.equals(access, from, to, other.access, otherFrom, otherTo)
                && DataQuality.isTheoretical(quality[trip]) == DataQuality.isTheoretical(other.quality[otherTrip]);
    }
}
