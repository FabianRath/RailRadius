package com.railradius.service;

import com.railradius.util.ResourceLines;
import lombok.AccessLevel;
import lombok.NoArgsConstructor;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;

/**
 * Station IDs that are gone, and the station each stands for now: feeds rename their stops, and a merge can keep
 * another feed's station. Written next to the store by the data refresh, one "old ID, tab, new ID" per line.
 */
@NoArgsConstructor(access = AccessLevel.PRIVATE)
final class MovedStations {

    static final String FILE_NAME = "moved-stations.tsv";
    private static final String SEPARATOR = "\t";
    // A station without a similar name must be this close to stand for the old one
    private static final double SAME_SPOT_METERS = 150;
    private static final double SAME_STATION_METERS = 1000;
    private static final double MIN_NAME_SIMILARITY = 0.4;
    private static final StationNameMatcher NAMES = new StationNameMatcher();

    /**
     * Where the old store's IDs that the new one lacks have gone.
     *
     * @param merged  the new store's merges: alias -> station, for all its feeds' stations
     * @param earlier the map written with the old store, whose targets may have moved again
     */
    static Map<String, String> between(StoreSummary before, StoreSummary after, Map<String, String> merged,
                                       Map<String, String> earlier) {
        PointGrid<ServedPlace> grid = ServedPlace.grid(after.stations().values());
        Map<String, String> moved = new TreeMap<>();
        for (String oldId : before.idsNotIn(after)) {
            String mergedInto = merged.get(oldId);
            if (mergedInto != null && after.stations().containsKey(mergedInto)) {
                moved.put(oldId, mergedInto);
            } else {
                sameStation(before.stations().get(oldId), grid).ifPresent(station -> moved.put(oldId, station.id()));
            }
        }
        earlier.forEach((oldId, id) -> {
            String now = after.stations().containsKey(id) ? id : moved.get(id);
            if (now != null && !after.stations().containsKey(oldId)) moved.putIfAbsent(oldId, now);
        });
        return moved;
    }

    private static Optional<ServedPlace> sameStation(ServedPlace old, PointGrid<ServedPlace> grid) {
        List<ServedPlace> near = grid.near(old.latitude(), old.longitude());
        Comparator<ServedPlace> byDistance = Comparator.comparingDouble(old::metersTo);
        Optional<ServedPlace> sameName = near.stream()
                .filter(station -> old.metersTo(station) <= SAME_STATION_METERS && isNamedLike(old, station))
                .min(byDistance);
        return sameName.isPresent() ? sameName
                : near.stream().filter(station -> old.metersTo(station) <= SAME_SPOT_METERS).min(byDistance);
    }

    static boolean isNamedLike(ServedPlace station, ServedPlace other) {
        return NAMES.similarity(station.name(), other.name()) >= MIN_NAME_SIMILARITY;
    }

    static Map<String, String> read(Path file) {
        Map<String, String> ids = new TreeMap<>();
        if (!Files.isRegularFile(file)) return ids;
        for (String line : ResourceLines.read(file)) {
            String[] oldAndNew = line.split(SEPARATOR);
            if (oldAndNew.length == 2) ids.put(oldAndNew[0], oldAndNew[1]);
        }
        return ids;
    }

    static void write(Path file, Map<String, String> ids) throws IOException {
        Files.write(file, new TreeMap<>(ids).entrySet().stream()
                .map(entry -> entry.getKey() + SEPARATOR + entry.getValue()).toList());
    }
}
