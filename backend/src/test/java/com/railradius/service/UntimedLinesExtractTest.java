package com.railradius.service;

import com.railradius.model.Station;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Path;
import java.util.List;

import static com.railradius.service.OsmPbfTestFiles.DATA_BLOB;
import static com.railradius.service.OsmPbfTestFiles.HEADER_BLOB;
import static com.railradius.service.OsmPbfTestFiles.block;
import static com.railradius.service.OsmPbfTestFiles.concat;
import static com.railradius.service.OsmPbfTestFiles.dense;
import static com.railradius.service.OsmPbfTestFiles.relation;
import static com.railradius.service.OsmPbfTestFiles.sortedHeader;
import static com.railradius.service.OsmPbfTestFiles.way;
import static com.railradius.service.OsmPbfTestFiles.zlibBlob;
import static org.assertj.core.api.Assertions.assertThat;

class UntimedLinesExtractTest {

    private static final List<String> STRINGS = List.of("", "railway", "rail", "route", "train", "stop", "platform",
            "name", "Upper", "Lower", "ref", "S7");
    private static final int RAILWAY = 1, RAIL = 2, ROUTE = 3, TRAIN = 4, STOP = 5, PLATFORM = 6, NAME = 7, UPPER = 8,
            LOWER = 9, REF = 10, S7 = 11;
    private static final int NODE = 0, WAY = 1;
    // Nodes 1 to 5 lie 0.1° (11 km) apart on a meridian; stations at nodes 1 and 2
    private static final double LONGITUDE = 16.0;
    private static final List<Station> STATIONS = List.of(station("a", 47.0), station("b", 47.1));
    // 0.0025° of latitude: 278 m
    private static final double NEAR_DEG = 0.0025;
    // 0.004° of latitude: 445 m
    private static final double FAR_DEG = 0.004;

    @TempDir
    Path tempDir;

    @Test
    void onlyARouteWithoutServedStopsIsUntimedAndNotDrawnWhereACoveredRouteRunsToo() throws IOException {
        Path file = extract();

        UntimedLinesExtract.UntimedRoutes untimed = UntimedLinesExtract.untimed(TrainRoutes.of(file), STATIONS);

        assertThat(untimed.track()).hasSize(1);
        assertThat(untimed.track().getFirst()).as("way 12")
                .isDeepEqualTo(new double[][] {{LONGITUDE, 47.2}, {LONGITUDE, 47.3}});
        assertThat(untimed.lines()).isEqualTo(new UntimedLineData(
                List.of(new UntimedLineData.Stop(3, "Upper", 47.2, LONGITUDE),
                        new UntimedLineData.Stop(4, "Lower", 47.3, LONGITUDE)),
                List.of(new UntimedLineData.Line("S7", null, null, null, List.of(0, 1)))));
    }

    @Test
    void aNewStoreTakesTheRoutesKeptNextToTheExtractAndWritesTheSame() throws IOException {
        Path extract = extract();
        TrainRoutes fromExtract = TrainRoutes.extract(extract);

        assertThat(TrainRoutes.of(extract)).usingRecursiveComparison().isEqualTo(fromExtract);
        assertThat(tempDir.resolve("routes.osm.pbf.routes")).exists();
        assertThat(TrainRoutes.of(extract)).as("read back").usingRecursiveComparison().isEqualTo(fromExtract);
    }

    @Test
    void theRoutesAreReadAgainFromAnotherExtract() throws IOException {
        TrainRoutes.of(extract());
        Path empty = OsmPbfTestFiles.write(tempDir.resolve("routes.osm.pbf"), zlibBlob(HEADER_BLOB, sortedHeader()));

        assertThat(TrainRoutes.of(empty).routes()).isEmpty();
    }

    @Test
    void aStopCountsAsServedWithinAFewHundredMetresOfAStation() {
        TrainRoutes.Route near = new TrainRoutes.Route(null, null, null, null, new long[] {1},
                List.of(new UntimedLineData.Stop(1, null, 47.0 + NEAR_DEG, LONGITUDE)));
        TrainRoutes.Route far = new TrainRoutes.Route(null, null, null, null, new long[] {2},
                List.of(new UntimedLineData.Stop(2, null, 47.0 + FAR_DEG, LONGITUDE)));

        assertThat(UntimedLinesExtract.untimedWayIds(
                UntimedLinesExtract.byCovered(List.of(near, far), STATIONS))).containsExactly(2L);
    }

    @Test
    void theLinesAreGeoJsonLineStringsInLongitudeLatitudeOrder() {
        double[][] line = {{LONGITUDE, 47.2}, {LONGITUDE, 47.3}};

        // The whole text: its key order must not change from run to run
        assertThat(UntimedLinesExtract.geoJson(List.<double[][]>of(line))).isEqualTo(
                "{\"type\":\"FeatureCollection\",\"features\":[{\"type\":\"Feature\",\"properties\":{},"
                + "\"geometry\":{\"type\":\"LineString\",\"coordinates\":[[16.0,47.2],[16.0,47.3]]}}]}");
    }

    /** Way 12 alone is untimed; route S7 rides nodes 3 and 4, which have names. */
    private Path extract() throws IOException {
        long[] ids = {1, 2, 3, 4, 5};
        long[] lats = {470_000_000, 471_000_000, 472_000_000, 473_000_000, 474_000_000};
        long[] lons = {160_000_000, 160_000_000, 160_000_000, 160_000_000, 160_000_000};
        // Nodes 3 and 4 have names, node 2 has none
        int[] nodeTags = {0, 0, NAME, UPPER, 0, NAME, LOWER, 0, 0};
        byte[] ways = concat(way(10, RAILWAY, RAIL, 1, 2), way(11, RAILWAY, RAIL, 2, 3), way(12, RAILWAY, RAIL, 3, 4),
                way(13, RAILWAY, RAIL, 4, 5), way(14, RAILWAY, RAIL, 5, 1));
        byte[] relations = concat(
                // Covered: both stops are stations
                route(new int[] {STOP, STOP, 0, 0}, new long[] {1, 2, 10, 11}, new int[] {NODE, NODE, WAY, WAY}),
                // One stop of three is a station: untimed, but way 11 is the covered route's track too; way 13 is
                // a platform
                route(new int[] {STOP, STOP, STOP, 0, 0, PLATFORM}, new long[] {2, 3, 4, 11, 12, 13},
                        new int[] {NODE, NODE, NODE, WAY, WAY, WAY}),
                // No stops: nothing tells whether a feed runs it
                route(new int[] {0}, new long[] {14}, new int[] {WAY}));
        return OsmPbfTestFiles.write(tempDir.resolve("routes.osm.pbf"), zlibBlob(HEADER_BLOB, sortedHeader()),
                zlibBlob(DATA_BLOB, block(STRINGS, dense(ids, lats, lons, nodeTags))),
                zlibBlob(DATA_BLOB, block(STRINGS, ways)), zlibBlob(DATA_BLOB, block(STRINGS, relations)));
    }

    private static byte[] route(int[] roles, long[] memberIds, int[] memberTypes) {
        return relation(memberIds[0], new int[] {ROUTE, REF}, new int[] {TRAIN, S7}, roles, memberIds, memberTypes);
    }

    private static Station station(String id, double latitude) {
        return new Station(id, id, latitude, LONGITUDE, null, null, null, null);
    }
}
