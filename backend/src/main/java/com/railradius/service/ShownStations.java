package com.railradius.service;

import com.railradius.dto.ReachableStationSummary;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * The stations a search shows as its rounds end: each once, with its path, never the start station. In the network reach
 * (#281) a path has no minutes, so none is sent.
 */
public final class ShownStations {

    private final String startId;
    private final JourneyLegBuilder legBuilder;
    private final NetworkMode mode;
    private final Set<String> shown = new HashSet<>();

    public ShownStations(String startId, JourneyLegBuilder legBuilder, NetworkMode mode) {
        this.startId = startId;
        this.legBuilder = legBuilder;
        this.mode = mode;
    }

    /** A round's stations not shown yet, described by the graph the search runs on. */
    public List<ReachableStationSummary> newInRound(ServedGraph served,
                                                    Map<String, CompactResult.PathSummary> roundPaths) {
        List<ReachableStationSummary> stations = new ArrayList<>();
        roundPaths.forEach((stopId, path) -> addIfNew(served, stations, stopId, path));
        return stations;
    }

    /** A result's stations not shown yet: all of a stored result, or those a round could not describe. */
    public List<ReachableStationSummary> newInResult(CompactResult result) {
        List<ReachableStationSummary> stations = new ArrayList<>();
        result.forEachStation(stopId -> !shown.contains(stopId),
                (stopId, path) -> addIfNew(result.served(), stations, stopId, path));
        return stations;
    }

    public int count() {
        return shown.size();
    }

    private void addIfNew(ServedGraph served, List<ReachableStationSummary> stations, String stopId,
                          CompactResult.PathSummary path) {
        if (stopId.equals(startId) || shown.contains(stopId)) return;
        legBuilder.toSummary(served, stopId, path, mode).ifPresent(station -> {
            stations.add(station);
            shown.add(stopId);
        });
    }
}
