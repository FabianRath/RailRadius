package com.railradius.service;

import com.railradius.util.GtfsTime;
import com.railradius.model.Station;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.nio.file.Path;
import java.time.InstantSource;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;
import java.util.stream.IntStream;

/**
 * Holds the {@link ServedGraph}: stations, the {@link TimetableStore} the search runs on, the
 * {@link TripInfo} of each store trip, how long each feed runs and the station search index. Filled from the binary
 * cache or from a load of the zips ({@link RailNetwork#servedData}). Each getter reads the served graph of that
 * moment; a reader that needs several values from one graph takes {@link #served} once.
 */
@Component
public class TransitGraph {

    private volatile ServedGraph served = ServedGraph.EMPTY;
    private final InstantSource clock;
    // Asked at each load, not kept, as the name data takes 20 MB of heap
    private final Supplier<StationNameLocalizer> nameLocalizer;

    @Autowired
    public TransitGraph(@Value(StationNameLocalizer.FILE_SETTING) String namesFile) {
        this(InstantSource.system(), () -> StationNameLocalizer.read(Path.of(namesFile)));
    }

    /** Without name data. */
    public TransitGraph() {
        this(InstantSource.system());
    }

    /** {@code clock} says which days are past (B31). */
    TransitGraph(InstantSource clock) {
        this(clock, () -> new StationNameLocalizer(StationNameData.EMPTY));
    }

    TransitGraph(InstantSource clock, Supplier<StationNameLocalizer> nameLocalizer) {
        this.clock = clock;
        this.nameLocalizer = nameLocalizer;
    }

    /** A graph whose today is fixed, so a search gives the same result on every day it runs. */
    static TransitGraph withToday(LocalDate today) {
        return new TransitGraph(InstantSource.fixed(today.atStartOfDay(GtfsTime.REFERENCE_ZONE).toInstant()));
    }

    /** The served graph now; empty before a load. */
    ServedGraph served() {
        return served;
    }

    /** Makes what a load or the binary cache gives the served graph, in one step (#18). */
    void serve(BinaryCacheStore.BinaryCacheData data) {
        serve(data, LineNetwork.timetabled(data.store()));
    }

    /** Like {@link #serve(BinaryCacheStore.BinaryCacheData)}, with lines without timetable for the network reach. */
    void serve(BinaryCacheStore.BinaryCacheData data, LineNetwork lines) {
        served = ServedGraph.of(data, lines, nameLocalizer.get());
    }

    public Station getStation(String stopId) {
        return served.station(stopId);
    }

    public Map<String, Station> getAllStations() {
        return served.stations();
    }

    /**
     * Today on the timetables' clock, which says which days are past (B31): the server's own zone may be another, and
     * the page keeps its results by this day too.
     */
    int todayEpochDay() {
        return (int) LocalDate.ofInstant(clock.instant(), GtfsTime.REFERENCE_ZONE).toEpochDay();
    }

    /** The trips in flat arrays for the search; empty before a load. */
    TimetableStore timetableStore() {
        return served.store();
    }

    /** How many stations the station's trips run to without a stop between: its edges. */
    public int nextStationCount(String stopId) {
        return served.store().nextStationCount(stopId);
    }

    /** How many trips the mode rides stop at the station; 0 for an unknown one. */
    public int stoppingTripCount(String stopId, NetworkMode mode) {
        LineNetwork lines = served.lines();
        return lines.stationIndex(stopId).stream()
                .map(station -> lines.stoppingTripCount(station, mode)).findFirst().orElse(0);
    }

    public boolean isDataLoaded() {
        ServedGraph graph = served;
        // Any trip, an expired feed's too: the theoretical mode searches those (#280)
        return !graph.stations().isEmpty() && graph.store().tripCount() > 0;
    }

    static Map<String, Object> statsOf(ServedGraph graph) {
        return Map.of(
                "stations", graph.stations().size(),
                "graphNodes", nodeCount(graph.store()),
                "totalEdges", edgeCount(graph.store())
        );
    }

    int stationCount() {
        return served.stations().size();
    }

    /** Stations with an edge. */
    int nodeCount() {
        return nodeCount(served.store());
    }

    int edgeCount() {
        return edgeCount(served.store());
    }

    private static int nodeCount(TimetableStore store) {
        return (int) nextStationCounts(store).filter(count -> count > 0).count();
    }

    private static int edgeCount(TimetableStore store) {
        return nextStationCounts(store).sum();
    }

    private static IntStream nextStationCounts(TimetableStore store) {
        return IntStream.range(0, store.stations().size()).map(store::nextStationCount);
    }

    /** How long each served feed runs, sorted by source; empty before a load. */
    List<FeedTimespan> feedTimespans() {
        return served.feeds();
    }
}
