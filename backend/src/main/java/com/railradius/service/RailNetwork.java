package com.railradius.service;

import com.railradius.dto.AppliedStationOverride;
import com.railradius.dto.RemovedStation;
import com.railradius.model.Station;
import lombok.extern.slf4j.Slf4j;

import java.util.ArrayList;
import java.util.BitSet;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.IntStream;

/**
 * The merged rail network of all feeds while they are loaded from the zips: stations, edges and every feed's trips.
 * The station merging needs those; the search needs only the {@link TimetableStore} built from them at the end
 * ({@link #servedData}), after which this is dropped. All IDs are canonical stop/trip IDs. The trips and edges name
 * a station by its number, which it gets when it is added; one merged into another keeps its number, and
 * {@link #mergeStations} moves the trips and edges to the other's.
 */
@Slf4j
final class RailNetwork {

    private final Map<String, Station> stations = new ConcurrentHashMap<>();
    // stop ID -> its names in other languages, from the feeds' translations.txt
    private final Map<String, Set<String>> translatedNames = new ConcurrentHashMap<>();
    private final Map<String, Integer> stationNumbers = new HashMap<>();
    private final List<Station> stationsByNumber = new ArrayList<>();
    // The feeds' trips, one after the other; within one they are in ID order
    private final List<TripColumns> trips = new ArrayList<>();
    // The edges the feeds' trips run between their own stops, in the order they were first used
    private final StationEdges legs = new StationEdges();
    // The edges to another station, between merged stations once they are
    private StationEdges neighbors = new StationEdges();
    // How many edges run to another station; read while a load fills the network (GtfsDataService)
    private volatile int edgeCount;
    // The trip pairs a passenger stays seated between, as their feeds say
    private final List<SeatTransfers.Pair> seatTransfers = new ArrayList<>();
    // source -> how long its trains run
    private final Map<String, FeedTimespan> feedTimespans = new ConcurrentHashMap<>();
    // feed's stop ID -> the minutes its transfers.txt gives a change there (#422), of merged stops too
    private final Map<String, Integer> publishedChangeMinutes = new HashMap<>();
    private final Map<String, Integer> minRunningDaysBySource = new ConcurrentHashMap<>();
    // What station-overrides.txt changed, and its lines that matched no stop; for the station sanity report
    private final List<AppliedStationOverride> appliedOverrides = new ArrayList<>();
    private List<String> unusedOverrides = List.of();
    // The trips the search can't take, each with the reason (TripLimits)
    private List<String> leftOutTrips = List.of();
    private final List<RemovedStation> removedStations = new ArrayList<>();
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

    /** The station's number in the trips and edges. */
    int stationNumber(String stopId) {
        return stationNumbers.get(stopId);
    }

    /** The station with this number, also after it was merged into another one. */
    Station station(int number) {
        return stationsByNumber.get(number);
    }

    /** How many station numbers there are, those of merged stations included. */
    int numberedStationCount() {
        return stationsByNumber.size();
    }

    /** The feeds' trips, in the order they were added; not copied. */
    List<TripColumns> trips() {
        return trips;
    }

    /** The edges trips run from one station to another without a stop between. */
    StationEdges neighbors() {
        return neighbors;
    }

    void addPublishedChangeMinutes(Map<String, Integer> minutesByStopId) {
        publishedChangeMinutes.putAll(minutesByStopId);
    }

    Map<String, Integer> publishedChangeMinutes() {
        return Collections.unmodifiableMap(publishedChangeMinutes);
    }

    /** The sources of the feeds with a calendar. */
    Set<String> loadedSources() {
        return Collections.unmodifiableSet(feedTimespans.keySet());
    }

    void addSeatTransfers(Collection<SeatTransfers.Pair> pairs) {
        seatTransfers.addAll(pairs);
    }

    List<SeatTransfers.Pair> seatTransfers() {
        return List.copyOf(seatTransfers);
    }

    int stationCount() {
        return stations.size();
    }

    int edgeCount() {
        return edgeCount;
    }

    int connectedStationCount() {
        BitSet connected = new BitSet();
        for (int edge = 0; edge < neighbors.size(); edge++) {
            connected.set(neighbors.from(edge));
            // Trains may only arrive there
            connected.set(neighbors.to(edge));
        }
        return connected.cardinality();
    }

    /**
     * What the app serves (S21): stations, translated names, the {@link TimetableStore} built from the trips without
     * the days before today ({@link PastDays}) and the {@link TripInfo} of each store trip. Uses the feeds' trips up,
     * so it can be asked once.
     */
    BinaryCacheStore.BinaryCacheData servedData(int todayEpochDay) {
        long startMs = System.currentTimeMillis();
        LaidOutTrips laidOut = layOutTrips(todayEpochDay);
        TimetableStoreBuilder.LaidOut built = laidOut.columns();
        PastDays.Pruned pruned = PastDays.dropped(built, todayEpochDay);
        TimetableStore store = pruned.store().withChangeTimes(new ChangeTimeRules().of(pruned.store(), this));
        log.info("Timetable store built in {} ms: {}", System.currentTimeMillis() - startMs, store.summary());
        log.info("Past days dropped: {} of {} trips and {} of {} stop events kept, {} of {} day patterns",
                store.tripCount(), built.parts().tripDayPattern().length, store.eventCount(),
                built.parts().evStation().length, store.dayPatterns().size(), built.parts().dayPatterns().size());
        int[] keptTrips = pruned.keptTrips();
        TripInfos storeTripInfos = new TripInfos(keptTrips.length);
        for (int trip = 0; trip < keptTrips.length; trip++) {
            storeTripInfos.set(trip, laidOut.infos().get(keptTrips[trip]));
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

    private record LaidOutTrips(TimetableStoreBuilder.LaidOut columns, List<TripInfo> infos) {}

    /**
     * Lets go of the feeds' trips, the largest part of a load, as the memory is needed when the past days are dropped
     * and the store is there twice. In a method of its own, so that no local variable keeps them.
     */
    private LaidOutTrips layOutTrips(int todayEpochDay) {
        MergedTrips merged = MergedTrips.of(this, todayEpochDay);
        trips.clear();
        return new LaidOutTrips(TimetableStoreBuilder.laidOut(merged),
                merged.trips().stream().map(MergedTrips.Trip::info).toList());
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
    Map<String, String> mergedStopIds() {
        return Map.copyOf(mergedInto);
    }

    void addFeedTimespan(FeedTimespan timespan, int minRunningDays) {
        feedTimespans.put(timespan.source(), timespan);
        minRunningDaysBySource.put(timespan.source(), minRunningDays);
    }

    /** On how many days a train of the feed must run at least ({@link RareTrainFilter}). */
    int minRunningDays(String source) {
        return minRunningDaysBySource.getOrDefault(source, RareTrainFilter.MIN_RUNNING_DAYS);
    }

    /** Adds the station unless there is one with its ID; returns its number. */
    int addStationIfAbsent(Station station) {
        stations.putIfAbsent(station.getId(), station);
        return stationNumbers.computeIfAbsent(station.getId(), id -> {
            stationsByNumber.add(station);
            return stationsByNumber.size() - 1;
        });
    }

    Set<String> translatedNames(String stopId) {
        return translatedNames.getOrDefault(stopId, Set.of());
    }

    void addTranslatedNames(String stopId, Collection<String> names) {
        translatedNames.computeIfAbsent(stopId, k -> new HashSet<>()).addAll(names);
    }

    /** Adds a feed's trips with their stations and edges, and takes over their columns. */
    void addTrips(FeedTrips feed) {
        if (feed.columns().tripCount() == 0) return;
        int[] numbers = feed.stations().stream().mapToInt(this::addStationIfAbsent).toArray();
        feed.columns().renumberStations(numbers);
        trips.add(feed.columns());
        for (int edge = 0; edge < feed.edges().size(); edge++) {
            int from = numbers[feed.edges().from(edge)];
            int to = numbers[feed.edges().to(edge)];
            legs.add(from, to);
            // From one platform of a station to another
            if (from == to) continue;
            neighbors.add(from, to);
        }
        edgeCount = neighbors.size();
        addSeatTransfers(feed.seatTransfers());
    }

    /**
     * Folds every alias stop into its canonical stop: edges, trips, translated names; then drops the alias. A
     * canonical stop may itself be an alias (A→B, B→C); A then ends up at C. Called once per network, also without
     * aliases, as it settles the trips that run an edge twice ({@link RepeatedLegs}).
     */
    void mergeStations(Map<String, String> aliasToCanonicalOrAlias) {
        Map<String, String> aliasToCanonical = resolveChains(aliasToCanonicalOrAlias);
        mergedInto.putAll(aliasToCanonical);
        mergeTrips(aliasToCanonical);
        for (Map.Entry<String, String> mapping : aliasToCanonical.entrySet()) {
            String alias = mapping.getKey();
            String canonical = mapping.getValue();
            Set<String> aliasTranslatedNames = translatedNames.remove(alias);
            if (aliasTranslatedNames != null) addTranslatedNames(canonical, aliasTranslatedNames);
            Station aliasStation = stations.remove(alias);
            if (aliasStation != null) {
                addAliasName(aliasStation, canonical);
                mergedStations.computeIfAbsent(canonical, k -> new ArrayList<>()).add(aliasStation);
            }
        }
    }

    /** The alias's own name becomes a search name of the canonical station: "Belfast" finds "Grand Central" (#78). */
    private void addAliasName(Station aliasStation, String canonical) {
        Station canonicalStation = stations.get(canonical);
        if (canonicalStation == null || aliasStation.getName() == null) return;
        if (aliasStation.getName().equals(canonicalStation.getName())) return;
        addTranslatedNames(canonical, List.of(aliasStation.getName()));
    }

    // Each merge step below remaps one hop only, so every alias must point straight at the end of its chain.
    // Otherwise, depending on the merge order, trips are left on removed or different stations (B19).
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

    private void mergeTrips(Map<String, String> aliasToCanonical) {
        int[] canonicalNumber = IntStream.range(0, stationsByNumber.size()).toArray();
        aliasToCanonical.forEach((alias, canonical) ->
                canonicalNumber[stationNumbers.get(alias)] = stationNumbers.get(canonical));
        new RepeatedLegs(legs, stationsByNumber).settle(trips,
                aliasToCanonical.keySet().stream().mapToInt(stationNumbers::get).toArray(), canonicalNumber);
        trips.parallelStream().forEach(columns -> columns.renumberStations(canonicalNumber));
        StationEdges merged = new StationEdges();
        for (int edge = 0; edge < neighbors.size(); edge++) {
            int from = canonicalNumber[neighbors.from(edge)];
            int to = canonicalNumber[neighbors.to(edge)];
            // A station that had an edge to its own alias keeps it, to itself
            if (from != to || from == neighbors.from(edge)) merged.add(from, to);
        }
        neighbors = merged;
        edgeCount = neighbors.size();
    }
}
