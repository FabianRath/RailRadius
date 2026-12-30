package com.railradius.service;

import com.railradius.model.Station;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.io.UncheckedIOException;
import java.nio.file.Path;
import java.util.Map;
import java.util.Optional;

/**
 * The station of an ID from a shared link, which its feed may have changed since (#424): then the station it stands
 * for now, by the {@link MovedStations} next to the store. Read once, as a deploy that replaces the file restarts the
 * app.
 */
@Slf4j
@Service
public class LinkedStations {

    private final TransitGraph graph;
    private final Map<String, String> movedStations;

    @Autowired
    public LinkedStations(TransitGraph graph, @Value(BinaryCacheStore.FILE_SETTING) String storeFile) {
        this(graph, Path.of(storeFile).resolveSibling(MovedStations.FILE_NAME));
    }

    LinkedStations(TransitGraph graph, Path movedStationsFile) {
        this.graph = graph;
        this.movedStations = read(movedStationsFile);
    }

    /** An ID that is served is never taken for an old one; empty for one that neither the graph nor the file knows. */
    public Optional<Station> find(String id) {
        return Optional.ofNullable(graph.getStation(id))
                .or(() -> Optional.ofNullable(movedStations.get(id)).map(graph::getStation));
    }

    // Without the file only the links to old IDs fail, which must not keep the app from starting
    private static Map<String, String> read(Path file) {
        try {
            return MovedStations.read(file);
        } catch (UncheckedIOException e) {
            log.warn("Links to stations whose ID has changed won't work: {} can't be read", file, e);
            return Map.of();
        }
    }
}
