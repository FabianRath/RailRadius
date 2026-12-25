package com.railradius.service;

import com.railradius.dto.AppliedStationOverride;
import com.railradius.dto.RemovedStation;
import com.railradius.model.Connection;
import com.railradius.model.Station;
import com.railradius.util.StopIds;
import lombok.extern.slf4j.Slf4j;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.stream.IntStream;
import java.util.stream.Stream;

/**
 * The merged rail network of all feeds while they are loaded from the zips: stations, edges, every trip's stops and
 * connections. The station merging needs those; the search needs only the {@link TimetableStore} built from them at
 * the end ({@link #servedData}), after which this is dropped. All IDs are canonical stop/trip IDs.
 */
@Slf4j
final class RailNetwork {

    private static final String EDGE_SEPARATOR = "->";
    private static final int MERGE_PROGRESS_LOG_INTERVAL = 1000;

    private final Map<String, Station> stations = new ConcurrentHashMap<>();
    // stop ID -> its names in other languages, from the feeds' translations.txt
    private final Map<String, Set<String>> translatedNames = new ConcurrentHashMap<>();
    // stop ID -> stop IDs reachable without an intermediate stop
    private final Map<String, Set<String>> neighbors = new ConcurrentHashMap<>();
    // "fromId->toId" -> every trip's connection along that edge
    private final Map<String, List<Connection>> connections = new ConcurrentHashMap<>();
    // trip ID -> ordered stop IDs
    private final Map<String, List<String>> tripStops = new ConcurrentHashMap<>();
    // trip ID -> its stops' StopAccess, in their order; only trips with a stop that is not open
    private final Map<String, byte[]> tripAccess = new ConcurrentHashMap<>();
    // trip ID -> train number, headsign and operator
    private final Map<String, TripInfo> tripInfos = new ConcurrentHashMap<>();
    // The trip pairs a passenger stays seated between, as their feeds say
    private final List<SeatTransfers.Pair> seatTransfers = new CopyOnWriteArrayList<>();
    // trip ID -> the vehicle's run it belongs to in its feed; only of feeds whose cut trains need it (TrainNumberFeeds)
    private final Map<String, String> tripBlocks = new ConcurrentHashMap<>();
    // service ID -> the days it runs; only services of rail trips
    private final Map<String, ServiceDays> services = new ConcurrentHashMap<>();
    // source -> how long its trains run
    private final Map<String, FeedTimespan> feedTimespans = new ConcurrentHashMap<>();
    private final Map<String, Integer> minRunningDaysBySource = new ConcurrentHashMap<>();
    // trip ID -> the days it runs, shared per service; trips without a known service are missing (every day)
    private final Map<String, ServiceDays> tripServiceDays = new ConcurrentHashMap<>();
    // trip ID -> its data quality; only trips that are not EXACT, which are few
    private final Map<String, DataQuality> estimatedTripQualities = new ConcurrentHashMap<>();
    // IDs of the trips only the theoretical mode rides: those of expired feeds (#280)
    private final Set<String> theoreticalTrips = Collections.newSetFromMap(new ConcurrentHashMap<>());
    // stop ID -> IDs of the trips that serve it
    private final Map<String, Set<String>> stopTrips = new ConcurrentHashMap<>();
    // What station-overrides.txt changed, and its lines that matched no stop; for the station sanity report
    private final List<AppliedStationOverride> appliedOverrides = new CopyOnWriteArrayList<>();
    private volatile List<String> unusedOverrides = List.of();
    // The trips the search can't take, each with the reason (SearchLimits)
    private volatile List<String> leftOutTrips = List.of();
    private final List<RemovedStation> removedStations = new CopyOnWriteArrayList<>();
    // alias stop ID -> the station it was merged into, straight to the end of its chain
    private final Map<String, String> mergedInto = new ConcurrentHashMap<>();
    // station ID -> the stops merged into it, whose names the display names choose from
    private final Map<String, List<Station>> mergedStations = new ConcurrentHashMap<>();

    Station getStation(String stopId) {
        return stations.get(stopId);
    }

    Collection<Station> stations() {
        return stations.values();
    }

    Set<String> getNeighbors(String stopId) {
        return neighbors.getOrDefault(stopId, Collections.emptySet());
    }

    List<Connection> getConnections(String fromId, String toId) {
        return connections.getOrDefault(edgeKey(fromId, toId), Collections.emptyList());
    }

    Set<String> getTripsAtStop(String stopId) {
        return stopTrips.getOrDefault(stopId, Collections.emptySet());
    }

    /** Those of the trips at the stop that let passengers on or off there; none at a place trains only pass. */
    Stream<String> passengerTripsAtStop(String stopId) {
        return getTripsAtStop(stopId).stream().filter(tripId -> {
            byte[] access = getStopAccess(tripId);
            if (access.length == 0) return true;
            List<String> stops = getStopsOnTrip(tripId);
            return IntStream.range(0, stops.size())
                    .anyMatch(stop -> stops.get(stop).equals(stopId) && !StopAccess.isClosed(access, stop));
        });
    }

    boolean isPassengerStop(String stopId) {
        return passengerTripsAtStop(stopId).findAny().isPresent();
    }

    List<String> getStopsOnTrip(String tripId) {
        return tripStops.getOrDefault(tripId, Collections.emptyList());
    }

    /** The {@link StopAccess} of the trip's stops, {@link StopAccess#ALL_OPEN} if all are open. */
    byte[] getStopAccess(String tripId) {
        return tripAccess.getOrDefault(tripId, StopAccess.ALL_OPEN);
    }

    /** The days the trip runs; {@link ServiceDays#EVERY_DAY} if its feed has no calendar entry for it. */
    ServiceDays getServiceDays(String tripId) {
        return tripServiceDays.getOrDefault(tripId, ServiceDays.EVERY_DAY);
    }

    TripInfo tripInfo(String tripId) {
        return tripInfos.get(tripId);
    }

    /** The info of a trip that only the store has, joined from the network's ({@link ThroughTrains}). */
    void addTripInfo(String tripId, TripInfo info) {
        tripInfos.put(tripId, info);
    }

    void addSeatTransfers(Collection<SeatTransfers.Pair> pairs) {
        seatTransfers.addAll(pairs);
    }

    List<SeatTransfers.Pair> seatTransfers() {
        return List.copyOf(seatTransfers);
    }

    void addBlocks(Map<String, String> blocks) {
        tripBlocks.putAll(blocks);
    }

    /** The trip's block in its feed; null if it has none or its feed's are not kept. */
    String block(String tripId) {
        return tripBlocks.get(tripId);
    }

    DataQuality getQuality(String tripId) {
        return estimatedTripQualities.getOrDefault(tripId, DataQuality.EXACT);
    }

    /** Whether only the theoretical mode rides the trip ({@link NetworkMode}). */
    boolean isTheoretical(String tripId) {
        return theoreticalTrips.contains(tripId);
    }

    Set<String> tripIds() {
        return Collections.unmodifiableSet(tripStops.keySet());
    }

    /** Trip ID -> its connections, in no particular order. */
    Map<String, List<Connection>> connectionsByTrip() {
        Map<String, List<Connection>> byTrip = new HashMap<>(tripStops.size() * 2);
        for (List<Connection> edgeConnections : connections.values()) {
            for (Connection c : edgeConnections) {
                byTrip.computeIfAbsent(c.getTripId(), k -> new ArrayList<>()).add(c);
            }
        }
        return byTrip;
    }

    int stationCount() {
        return stations.size();
    }

    int nodeCount() {
        return neighbors.size();
    }

    int edgeCount() {
        return neighbors.values().stream().mapToInt(Set::size).sum();
    }

    long connectedStationCount() {
        return stations.keySet().stream().filter(id -> !getNeighbors(id).isEmpty()).count();
    }

    /**
     * What the app serves (S21): stations, translated names, the {@link TimetableStore} built from the trips without
     * the days before today ({@link PastDays}) and the {@link TripInfo} of each store trip.
     */
    BinaryCacheStore.BinaryCacheData servedData(int todayEpochDay) {
        TimetableStore built = TimetableStore.build(this, todayEpochDay);
        TimetableStore store = PastDays.dropped(built, todayEpochDay);
        log.info("Past days dropped: {} of {} trips and {} of {} stop events kept, {} of {} day patterns",
                store.tripCount(), built.tripCount(), store.eventCount(), built.eventCount(),
                store.dayPatterns().size(), built.dayPatterns().size());
        TripInfos storeTripInfos = new TripInfos(store.tripCount());
        for (int trip = 0; trip < store.tripCount(); trip++) {
            String tripId = store.tripId(trip);
            TripInfo info = tripInfos.get(tripId);
            if (info == null) throw new IllegalStateException("No trip info for " + tripId);
            storeTripInfos.set(trip, info);
        }
        List<FeedTimespan> feeds = feedTimespans.values().stream()
                .sorted(Comparator.comparing(FeedTimespan::source))
                .toList();
        // Not the places every train only passes
        List<Station> servedStations = stations.values().stream()
                .filter(station -> store.stations().indexOf(station.getId()).isPresent()).toList();
        return new BinaryCacheStore.BinaryCacheData(servedStations,
                Collections.unmodifiableMap(translatedNames), Map.of(), storeTripInfos, feeds, store);
    }

    void addAppliedOverride(AppliedStationOverride applied) {
        appliedOverrides.add(applied);
    }

    List<AppliedStationOverride> appliedOverrides() {
        return List.copyOf(appliedOverrides);
    }

    void setUnusedOverrides(List<String> unused) {
        unusedOverrides = List.copyOf(unused);
    }

    List<String> unusedOverrides() {
        return unusedOverrides;
    }

    void setLeftOutTrips(List<String> leftOut) {
        leftOutTrips = List.copyOf(leftOut);
    }

    List<String> leftOutTrips() {
        return leftOutTrips;
    }

    void addRemovedStation(RemovedStation removed) {
        removedStations.add(removed);
    }

    List<RemovedStation> removedStations() {
        return List.copyOf(removedStations);
    }

    /** The ID of the station a stop was merged into; the stop's own ID if it was not merged. */
    String stationOf(String stopId) {
        return mergedInto.getOrDefault(stopId, stopId);
    }

    /** The stops merged into the station, as their feeds have them; empty for most. */
    List<Station> mergedStations(String stopId) {
        return mergedStations.getOrDefault(stopId, List.of());
    }

    /** Each merged stop and the station it ended up in. */
    Map<String, String> mergedStations() {
        return Map.copyOf(mergedInto);
    }

    void addFeedTimespan(FeedTimespan timespan, int minRunningDays) {
        feedTimespans.put(timespan.source(), timespan);
        minRunningDaysBySource.put(timespan.source(), minRunningDays);
    }

    /** On how many days a train of the trip's feed must run at least ({@link RareTrainFilter}). */
    int minRunningDays(String tripId) {
        return minRunningDaysBySource.getOrDefault(StopIds.source(tripId), RareTrainFilter.MIN_RUNNING_DAYS);
    }

    void addStationIfAbsent(Station station) {
        stations.putIfAbsent(station.getId(), station);
    }

    Set<String> translatedNames(String stopId) {
        return translatedNames.getOrDefault(stopId, Set.of());
    }

    void addTranslatedNames(String stopId, Collection<String> names) {
        translatedNames.computeIfAbsent(stopId, k -> new HashSet<>()).addAll(names);
    }

    void addServices(Map<String, ServiceDays> serviceDaysById) {
        services.putAll(serviceDaysById);
    }

    /** A trip whose every stop is open to passengers. */
    void addTrip(String tripId, List<String> stopIds, TripInfo info, String serviceId, DataQuality quality) {
        addTrip(tripId, stopIds, StopAccess.ALL_OPEN, info, serviceId, quality);
    }

    /** serviceId may be null or unknown; the trip then runs every day. Add its service first. */
    void addTrip(String tripId, List<String> stopIds, byte[] access, TripInfo info, String serviceId,
                 DataQuality quality) {
        if (access.length > 0) tripAccess.put(tripId, access);
        tripStops.put(tripId, stopIds);
        tripInfos.put(tripId, info);
        if (quality.isEstimated()) estimatedTripQualities.put(tripId, quality);
        ServiceDays days = serviceId != null ? services.get(serviceId) : null;
        if (days != null) tripServiceDays.put(tripId, days);
        for (String stopId : stopIds) {
            stopTrips.computeIfAbsent(stopId, k -> new HashSet<>()).add(tripId);
        }
    }

    /** Marks an added trip as one only the theoretical mode rides. */
    void markTheoretical(String tripId) {
        theoreticalTrips.add(tripId);
    }

    void addConnection(Connection connection) {
        // From one platform of a station to another, as in mergeConnections
        if (!connection.getFromStopId().equals(connection.getToStopId())) {
            neighbors.computeIfAbsent(connection.getFromStopId(), k -> new HashSet<>()).add(connection.getToStopId());
        }
        connections.computeIfAbsent(edgeKey(connection.getFromStopId(), connection.getToStopId()),
                k -> new ArrayList<>()).add(connection);
    }

    /**
     * Folds every alias stop into its canonical stop: edges, connections, trips, translated names; then drops the
     * alias. A canonical stop may itself be an alias (A→B, B→C); A then ends up at C.
     */
    void mergeStations(Map<String, String> aliasToCanonicalOrAlias) {
        Map<String, String> aliasToCanonical = resolveChains(aliasToCanonicalOrAlias);
        mergedInto.replaceAll((alias, canonical) -> aliasToCanonical.getOrDefault(canonical, canonical));
        mergedInto.putAll(aliasToCanonical);
        int merged = 0;
        for (Map.Entry<String, String> mapping : aliasToCanonical.entrySet()) {
            if (++merged % MERGE_PROGRESS_LOG_INTERVAL == 0) {
                log.info("  Applying remapping: {}/{} completed", merged, aliasToCanonical.size());
            }
            String alias = mapping.getKey();
            String canonical = mapping.getValue();
            mergeEdges(alias, canonical, aliasToCanonical);
            mergeConnections(alias, aliasToCanonical);
            mergeTrips(alias, canonical);
            Set<String> aliasTranslatedNames = translatedNames.remove(alias);
            if (aliasTranslatedNames != null) addTranslatedNames(canonical, aliasTranslatedNames);
            addAliasName(alias, canonical);
            Station aliasStation = stations.remove(alias);
            if (aliasStation != null) {
                List<Station> stops = mergedStations.computeIfAbsent(canonical, k -> new ArrayList<>());
                stops.add(aliasStation);
                List<Station> earlier = mergedStations.remove(alias);
                if (earlier != null) stops.addAll(earlier);
            }
        }
    }

    /** The alias's own name becomes a search name of the canonical station: "Belfast" finds "Grand Central" (#78). */
    private void addAliasName(String alias, String canonical) {
        Station aliasStation = stations.get(alias);
        Station canonicalStation = stations.get(canonical);
        if (aliasStation == null || canonicalStation == null || aliasStation.getName() == null) return;
        if (aliasStation.getName().equals(canonicalStation.getName())) return;
        addTranslatedNames(canonical, List.of(aliasStation.getName()));
    }

    // Each merge step below remaps one hop only, so every alias must point straight at the end of its chain.
    // Otherwise, depending on the merge order, trips and connections are left on removed or different stations (B19).
    private static Map<String, String> resolveChains(Map<String, String> aliasToCanonical) {
        Map<String, String> resolved = new HashMap<>(aliasToCanonical.size() * 2);
        for (String alias : aliasToCanonical.keySet()) {
            resolved.put(alias, canonicalOf(alias, aliasToCanonical));
        }
        return resolved;
    }

    /** The stop at the end of the stop's alias chain; the stop itself if it is no alias. */
    static String canonicalOf(String stopId, Map<String, String> aliasToCanonical) {
        String target = stopId;
        for (int hops = 0; aliasToCanonical.containsKey(target); hops++) {
            if (hops > aliasToCanonical.size()) throw new IllegalStateException("Station merge cycle at " + stopId);
            target = aliasToCanonical.get(target);
        }
        return target;
    }

    private void mergeEdges(String alias, String canonical, Map<String, String> aliasToCanonical) {
        Set<String> aliasNeighbors = neighbors.remove(alias);
        if (aliasNeighbors != null) {
            Set<String> canonicalNeighbors = neighbors.computeIfAbsent(canonical, k -> new HashSet<>());
            for (String neighbor : aliasNeighbors) {
                String remapped = aliasToCanonical.getOrDefault(neighbor, neighbor);
                if (!remapped.equals(canonical)) canonicalNeighbors.add(remapped);
            }
        }
        for (Set<String> targets : neighbors.values()) {
            if (targets.remove(alias)) targets.add(canonical);
        }
    }

    private void mergeConnections(String alias, Map<String, String> aliasToCanonical) {
        List<String> keysToRemap = connections.keySet().stream()
                .filter(key -> key.startsWith(alias + EDGE_SEPARATOR) || key.endsWith(EDGE_SEPARATOR + alias))
                .toList();
        for (String oldKey : keysToRemap) {
            List<Connection> edgeConnections = connections.remove(oldKey);
            String[] ends = oldKey.split(EDGE_SEPARATOR);
            String newFrom = aliasToCanonical.getOrDefault(ends[0], ends[0]);
            String newTo = aliasToCanonical.getOrDefault(ends[1], ends[1]);
            // Also where both ends are one station now: past a stop closed to passengers there, such as a border point,
            // the train's next leg starts with this one (PassengerStops)
            for (Connection c : edgeConnections) {
                c.setFromStopId(newFrom);
                c.setToStopId(newTo);
            }
            connections.computeIfAbsent(edgeKey(newFrom, newTo), k -> new ArrayList<>()).addAll(edgeConnections);
        }
    }

    private void mergeTrips(String alias, String canonical) {
        Set<String> aliasTrips = stopTrips.remove(alias);
        if (aliasTrips == null) return;
        stopTrips.computeIfAbsent(canonical, k -> new HashSet<>()).addAll(aliasTrips);
        for (String tripId : aliasTrips) {
            List<String> stops = tripStops.get(tripId);
            if (stops == null) continue;
            stops.replaceAll(stopId -> stopId.equals(alias) ? canonical : stopId);
        }
    }

    private static String edgeKey(String fromId, String toId) {
        return fromId + EDGE_SEPARATOR + toId;
    }
}
