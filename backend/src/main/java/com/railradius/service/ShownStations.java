package com.railradius.service;

import com.railradius.dto.ReachableStationSummary;
import com.railradius.model.Station;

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

    /**
     * A station and its path. It is listed if it is one of {@link ServedGraph#stations}, which the labels name, and
     * not one only lines without timetable serve.
     */
    record Found(Station station, CompactResult.PathSummary path, boolean listed) {}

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
    List<Found> newInRound(ServedGraph served, Map<String, CompactResult.PathSummary> roundPaths) {
        List<Found> stations = new ArrayList<>();
        roundPaths.forEach((stopId, path) -> addIfNew(served, stations, stopId, path));
        return stations;
    }

    /** A result's stations not shown yet: all of a stored result, or those a round could not describe. */
    List<Found> newInResult(CompactResult result) {
        // After the rounds of a new search all are shown, and going over them again would find none
        if (shown.size() == result.stationCount() - 1) return List.of();
        List<Found> stations = new ArrayList<>();
        result.forEachStation(stopId -> !shown.contains(stopId),
                (stopId, path) -> addIfNew(result.served(), stations, stopId, path));
        return stations;
    }

    public int count() {
        return shown.size();
    }

    NetworkMode mode() {
        return mode;
    }

    /** The station sent whole, for a page that has no label for it. */
    ReachableStationSummary summary(Found found) {
        return legBuilder.toSummary(found.station(), found.path(), mode);
    }

    private void addIfNew(ServedGraph served, List<Found> stations, String stopId, CompactResult.PathSummary path) {
        if (stopId.equals(startId) || shown.contains(stopId)) return;
        Station listed = served.stations().get(stopId);
        Station station = listed != null ? listed : served.station(stopId);
        if (station == null) return;
        stations.add(new Found(station, path, listed != null));
        shown.add(stopId);
    }
}
