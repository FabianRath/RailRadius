package com.railradius.service;

import com.railradius.model.Station;
import com.railradius.util.ContentVersion;
import com.railradius.util.Coordinates;
import com.railradius.util.StopIds;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalInt;

/**
 * The rail lines without timetable that the network reach rides (#297), from the file scripts/rail-tiles.sh writes
 * with the tiles that draw them. Their stops join the served stations by the rules {@link StationDeduplicator} has
 * for the stops of two feeds; a stop no station matches becomes a station of its own, one per name and place.
 */
@Service
@Slf4j
public class UntimedLines {

    // The source of the stations only these lines serve: osm:<node ID>
    private static final String SOURCE = "osm";

    private final UntimedLineData data;
    private final CountryLocator countryLocator;

    @Autowired
    public UntimedLines(@Value("${railradius.untimed-lines.file:data/untimed-lines.json}") String file,
                        CountryLocator countryLocator) {
        this(readOrEmpty(Path.of(file)), countryLocator);
    }

    UntimedLines(UntimedLineData data, CountryLocator countryLocator) {
        this.data = data;
        this.countryLocator = countryLocator;
    }

    /** The store's trips with the lines without timetable, joined at the stations of the store. */
    LineNetwork joinedTo(List<Station> stations, TimetableStore store) {
        if (data.lines().isEmpty()) return LineNetwork.timetabled(store);
        StopJoiner joiner = new StopJoiner(stations, store);
        int[] stationOfStop = data.stops().stream().mapToInt(joiner::stationIndex).toArray();
        List<LineNetwork.UntimedLine> lines = new ArrayList<>();
        // The other way round after all lines, so where OSM maps both directions the mapped one names the ride
        List<LineNetwork.UntimedLine> reversed = new ArrayList<>();
        for (UntimedLineData.Line line : data.lines()) {
            int[] indexes = stationIndexes(line, stationOfStop);
            if (indexes.length < 2) continue;
            lines.add(untimedLine(line, line.to(), indexes));
            reversed.add(untimedLine(line, line.from(), reversed(indexes)));
        }
        lines.addAll(reversed);
        // In parallel, as each is a ray cast through the borders and a start would wait for them one after the other
        joiner.added.parallelStream().forEach(station -> station.setCountry(countryLocator
                .countryAt(station.getLatitude(), station.getLongitude()).orElse(null)));
        log.info("Lines without timetable: {} in both directions, {} stations of their own, {} stops at served ones",
                reversed.size(), joiner.added.size(), joiner.joinedStops);
        return new LineNetwork(store, joiner.added, lines);
    }

    private static LineNetwork.UntimedLine untimedLine(UntimedLineData.Line line, String headsign, int[] stations) {
        return new LineNetwork.UntimedLine(line.name(), new TripInfo(null, headsign, line.operator()), stations);
    }

    /** The line's stations in order; two stops in a row at one station are one. */
    private static int[] stationIndexes(UntimedLineData.Line line, int[] stationOfStop) {
        IntList stations = new IntList();
        for (int stop : line.stops()) {
            int station = stationOfStop[stop];
            if (stations.size() == 0 || stations.get(stations.size() - 1) != station) stations.add(station);
        }
        return stations.toArray();
    }

    private static int[] reversed(int[] stations) {
        int[] reversed = new int[stations.length];
        for (int i = 0; i < stations.length; i++) reversed[i] = stations[stations.length - 1 - i];
        return reversed;
    }

    private static UntimedLineData readOrEmpty(Path file) {
        if (!Files.isRegularFile(file)) {
            log.info("No lines without timetable at {}: the network reach rides timetabled lines only; build them "
                    + "with scripts/rail-tiles.sh", file.toAbsolutePath());
            return UntimedLineData.EMPTY;
        }
        try {
            UntimedLineData data = UntimedLineData.read(file);
            BuildInfo.log(file, ContentVersion.sha256(List.of(file)));
            return data;
        } catch (IOException e) {
            log.warn("Lines without timetable {} unreadable: the network reach rides timetabled lines only", file, e);
            return UntimedLineData.EMPTY;
        }
    }

    /** Finds each stop's station: the served one at the same place, else one it adds. */
    private final class StopJoiner {

        /** Stops of one name near each other, a platform or direction each, and their station. */
        private record StopGroup(UntimedLineData.Stop first, int station) {
        }

        private final TimetableStore store;
        private final PointGrid<Station> served;
        private final StationNameMatcher nameMatcher = new StationNameMatcher();
        private final Map<String, List<StopGroup>> groupsByName = new HashMap<>();
        private final List<Station> added = new ArrayList<>();
        private int joinedStops;

        StopJoiner(List<Station> stations, TimetableStore store) {
            this.store = store;
            this.served = new PointGrid<>(stations.stream()
                    .filter(Station::hasCoordinates)
                    .filter(station -> store.stations().indexOf(station.getId()).isPresent()).toList(),
                    StationDeduplicator.CROSS_BORDER_CELL_SIZE_DEG, Station::getLatitude, Station::getLongitude);
        }

        int stationIndex(UntimedLineData.Stop stop) {
            List<StopGroup> groups = groupsByName.computeIfAbsent(stop.name(), name -> new ArrayList<>());
            StopGroup group = groups.stream().filter(earlier -> StationDeduplicator.withinSameNameDistance(
                            earlier.first().latitude(), earlier.first().longitude(), stop.latitude(),
                            stop.longitude()))
                    .findFirst().orElse(null);
            if (group == null) {
                group = new StopGroup(stop, servedStation(stop).orElseGet(() -> addStation(stop)));
                groups.add(group);
            }
            if (group.station() < store.stations().size()) joinedStops++;
            return group.station();
        }

        private OptionalInt servedStation(UntimedLineData.Stop stop) {
            Optional<Station> nearest = served.near(stop.latitude(), stop.longitude()).stream()
                    .filter(station -> StationDeduplicator.sameStationReason(nameMatcher, stop.name(),
                            stop.latitude(), stop.longitude(), station).isPresent())
                    .min(Comparator.comparingDouble(station -> Coordinates.distanceMeters(stop.latitude(),
                            stop.longitude(), station.getLatitude(), station.getLongitude())));
            return nearest.isEmpty() ? OptionalInt.empty() : store.stations().indexOf(nearest.get().getId());
        }

        private int addStation(UntimedLineData.Stop stop) {
            added.add(Station.builder()
                    .id(StopIds.of(SOURCE, String.valueOf(stop.osmId())))
                    .name(stop.name())
                    .latitude(stop.latitude())
                    .longitude(stop.longitude())
                    .build());
            return store.stations().size() + added.size() - 1;
        }
    }
}
