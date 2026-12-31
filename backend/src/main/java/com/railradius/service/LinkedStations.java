package com.railradius.service;

import com.railradius.model.Station;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.nio.file.Path;
import java.util.Map;
import java.util.Optional;

/**
 * The station of an ID from a shared link, which its feed may have changed since (#424): then the station it stands
 * for now, by the {@link MovedStations} next to the store. Read once, as a deploy that replaces the file restarts the
 * app.
 */
@Service
public class LinkedStations {

    private final TransitGraph graph;
    private final Map<String, String> movedStations;

    public LinkedStations(TransitGraph graph, @Value(BinaryCacheStore.FILE_SETTING) String storeFile) {
        this.graph = graph;
        this.movedStations = MovedStations.readBeside(Path.of(storeFile));
    }

    /** An ID that is served is never taken for an old one; empty for one that neither the graph nor the file knows. */
    public Optional<Station> find(String id) {
        return Optional.ofNullable(graph.getStation(id))
                .or(() -> Optional.ofNullable(movedStations.get(id)).map(graph::getStation));
    }
}
