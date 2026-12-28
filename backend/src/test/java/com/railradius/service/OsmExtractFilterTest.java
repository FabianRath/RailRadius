package com.railradius.service;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.stream.LongStream;

import static com.railradius.service.OsmPbfTestFiles.DATA_BLOB;
import static com.railradius.service.OsmPbfTestFiles.HEADER_BLOB;
import static com.railradius.service.OsmPbfTestFiles.block;
import static com.railradius.service.OsmPbfTestFiles.bytesField;
import static com.railradius.service.OsmPbfTestFiles.concat;
import static com.railradius.service.OsmPbfTestFiles.dense;
import static com.railradius.service.OsmPbfTestFiles.rawBlob;
import static com.railradius.service.OsmPbfTestFiles.relation;
import static com.railradius.service.OsmPbfTestFiles.sortedHeader;
import static com.railradius.service.OsmPbfTestFiles.varintField;
import static com.railradius.service.OsmPbfTestFiles.way;
import static com.railradius.service.OsmPbfTestFiles.zlibBlob;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class OsmExtractFilterTest {

    private static final List<String> RAIL = List.of("w/railway", "r/route=train");
    private static final List<String> NAMES = List.of("n/place=city,town,village", "n/railway=station,halt");
    private static final List<String> STRINGS =
            List.of("", "railway", "rail", "highway", "primary", "route", "train", "bus", "station", "place", "town");
    private static final int RAILWAY = 1, RAILWAY_RAIL = 2, HIGHWAY = 3, PRIMARY = 4, ROUTE = 5, TRAIN = 6, BUS = 7;
    private static final int STATION = 8, PLACE = 9, TOWN = 10;
    private static final int NODE = 0, WAY = 1, RELATION = 2;
    // Above the ID of every node here
    private static final int MAX_ID = 100;

    @TempDir
    Path tempDir;

    @Test
    void aTrainRouteBringsItsMemberRelationsAndTheirWaysAndNodes() throws IOException {
        Path source = write(nodes(1, 2, 3, 4, 5, 6, 7),
                concat(way(10, HIGHWAY, PRIMARY, 2, 3), way(11, HIGHWAY, PRIMARY, 4, 5)),
                // 20 is matched and refers to 22, which has no tag of its own and refers back to 20 and on to 23
                concat(relation(20, new int[] {ROUTE}, new int[] {TRAIN}, new int[] {0, 0}, new long[] {1, 22},
                                new int[] {NODE, RELATION}),
                        relation(21, new int[] {ROUTE}, new int[] {BUS}, new int[] {0}, new long[] {11},
                                new int[] {WAY}),
                        relation(22, new int[] {HIGHWAY}, new int[] {PRIMARY}, new int[] {0, 0}, new long[] {20, 23},
                                new int[] {RELATION, RELATION}),
                        relation(23, new int[] {HIGHWAY}, new int[] {PRIMARY}, new int[] {0, 0}, new long[] {10, 7},
                                new int[] {WAY, NODE})));

        Path rail = filter(source, RAIL).getFirst();

        assertThat(nodeIds(rail)).containsExactly(1L, 2L, 3L, 7L);
        List<String> ways = new ArrayList<>();
        OsmPbfReader.readWays(rail, "highway", (id, nodeIds, tags) -> ways.add(id + " " + Arrays.toString(nodeIds)));
        assertThat(ways).containsExactly("10 [2, 3]");
        List<Map<String, String>> relationTags = new ArrayList<>();
        OsmPbfReader.readRelations(rail, "highway", "primary", (members, tags) -> relationTags.add(tags));
        OsmPbfReader.readRelations(rail, "route", "train", (members, tags) -> relationTags.add(tags));
        assertThat(relationTags).hasSize(3);
    }

    @Test
    void twoCopiesOfOneReadHoldOnlyWhatTheirOwnFiltersAskFor() throws IOException {
        byte[] nodes = dense(new long[] {1, 2, 3, 4}, new long[] {10, 20, 30, 40}, new long[] {-10, -20, -30, -40},
                new int[] {0, RAILWAY, STATION, 0, PLACE, TOWN, 0, PLACE, RAILWAY_RAIL, 0});
        Path source = write(nodes, concat(way(10, RAILWAY, RAILWAY_RAIL, 2, 1), way(11, HIGHWAY, PRIMARY, 3, 4)));

        List<Path> copies = filter(source, RAIL, NAMES);

        assertThat(nodeIds(copies.getFirst())).containsExactly(1L, 2L);
        assertThat(wayIds(copies.getFirst(), "railway")).containsExactly(10L);
        List<String> named = new ArrayList<>();
        OsmPbfReader.readTaggedNodes(copies.getLast(),
                (id, lat, lon, tags) -> named.add(id + " " + lat + " " + lon + tags));
        assertThat(named).containsExactly("2 20 -20{railway=station}", "3 30 -30{place=town}");
        assertThat(nodeIds(copies.getLast())).containsExactly(2L, 3L);
    }

    @Test
    void aFileThatIsNotSortedFailsInsteadOfLosingObjects() throws IOException {
        Path wayFirst = write(way(10, RAILWAY, RAILWAY_RAIL, 1), nodes(1), way(12, RAILWAY, RAILWAY_RAIL, 1));
        Path mixedBlock = write(concat(nodes(1), way(10, RAILWAY, RAILWAY_RAIL, 1)));
        Path idsFalling = write(nodes(5), nodes(3), way(10, RAILWAY, RAILWAY_RAIL, 3));

        for (Path source : List.of(wayFirst, mixedBlock, idsFalling)) assertRefused(source, RAIL);
    }

    @Test
    void aFileNotMarkedAsSortedFailsAlsoWhenOnlyItsNodesAreRead() throws IOException {
        Path source = writeWithHeader(new byte[0], nodes(1), way(10, RAILWAY, RAILWAY_RAIL, 1), nodes(2));

        assertRefused(source, NAMES);
    }

    @Test
    void aFileWithoutAHeaderBlockFailsInsteadOfLosingItsFirstBlock() throws IOException {
        Path source = OsmPbfTestFiles.write(tempDir.resolve("source.osm.pbf"),
                zlibBlob(DATA_BLOB, block(STRINGS, nodes(1))), zlibBlob(DATA_BLOB, block(STRINGS, nodes(2))));

        assertRefused(source, NAMES);
    }

    @Test
    void waysAndRelationsInOneGroupFail() throws IOException {
        byte[] route = relation(20, new int[] {ROUTE}, new int[] {TRAIN}, new int[] {0}, new long[] {10},
                new int[] {WAY});
        byte[] track = way(10, RAILWAY, RAILWAY_RAIL, 1);

        assertRefused(write(nodes(1), concat(track, route)), RAIL);
        assertRefused(write(nodes(1), concat(route, track)), RAIL);
    }

    @Test
    void referencesToNegativeIdsFail() throws IOException {
        byte[] track = way(10, RAILWAY, RAILWAY_RAIL, 1);

        assertRefused(write(nodes(1), way(10, RAILWAY, RAILWAY_RAIL, -1)), RAIL);
        for (int type : List.of(NODE, WAY, RELATION)) {
            assertRefused(write(nodes(1), track, relation(20, new int[] {ROUTE}, new int[] {TRAIN}, new int[] {0},
                    new long[] {-1}, new int[] {type})), RAIL);
        }
    }

    @Test
    void deletedObjectsFail() throws IOException {
        // The info messages' field for visible: one value for a way, a packed list for dense nodes
        byte[] deletedWay = bytesField(3, concat(varintField(1, 10), bytesField(2, new byte[] {RAILWAY}),
                bytesField(3, new byte[] {RAILWAY_RAIL}), bytesField(4, varintField(6, 0))));
        byte[] oneTaggedNode = concat(bytesField(1, new byte[] {2}), bytesField(8, new byte[] {2}),
                bytesField(9, new byte[] {2}), bytesField(10, new byte[] {RAILWAY, STATION, 0}));
        byte[] deletedNode = bytesField(2, concat(oneTaggedNode, bytesField(5, bytesField(6, new byte[] {0}))));

        assertRefused(write(nodes(1), deletedWay), RAIL);
        assertRefused(write(deletedNode), NAMES);
    }

    @Test
    void severalKeysAndSpacesInAFilterMeanWhatTheyMeanToOsmium() throws IOException {
        Path source = write(nodes(1, 2, 3), concat(way(10, RAILWAY, RAILWAY_RAIL, 1), way(11, HIGHWAY, PRIMARY, 2),
                way(12, PLACE, TOWN, 3)));

        assertThat(nodeIds(filter(source, List.of("w/highway, railway")).getFirst())).containsExactly(1L, 2L);
        assertThat(nodeIds(filter(source, List.of("w/ highway,place = primary , town")).getFirst()))
                .containsExactly(2L, 3L);
        for (String unknown : List.of("railway", "nw/railway", "w/rail*", "w/railway!=rail", "w/railway=*")) {
            assertThatThrownBy(() -> filter(source, List.of(unknown))).isInstanceOf(IllegalArgumentException.class);
        }
    }

    @SafeVarargs
    private void assertRefused(Path source, List<String>... filters) {
        assertThatThrownBy(() -> filter(source, filters))
                .isInstanceOfAny(IOException.class, IllegalStateException.class);
    }

    private Path write(byte[]... groups) throws IOException {
        return writeWithHeader(sortedHeader(), groups);
    }

    /** One block per group, compressed and raw in turn. */
    private Path writeWithHeader(byte[] header, byte[]... groups) throws IOException {
        byte[][] blobs = new byte[groups.length + 1][];
        blobs[0] = zlibBlob(HEADER_BLOB, header);
        for (int g = 0; g < groups.length; g++) {
            byte[] data = block(STRINGS, groups[g]);
            blobs[g + 1] = g % 2 == 0 ? zlibBlob(DATA_BLOB, data) : rawBlob(DATA_BLOB, data);
        }
        return OsmPbfTestFiles.write(tempDir.resolve("source.osm.pbf"), blobs);
    }

    @SafeVarargs
    private List<Path> filter(Path source, List<String>... filters) throws IOException {
        List<Path> copies = new ArrayList<>();
        for (int c = 0; c < filters.length; c++) copies.add(tempDir.resolve("copy" + c + ".osm.pbf"));
        OsmExtractFilter.filter(source, copies, List.of(filters));
        return copies;
    }

    private static byte[] nodes(long... ids) {
        return dense(ids, ids, ids);
    }

    private static List<Long> nodeIds(Path file) throws IOException {
        Queue<Long> ids = new ConcurrentLinkedQueue<>();
        OsmPbfReader.readPositions(file, LongStream.rangeClosed(0, MAX_ID).toArray(),
                (index, lat, lon) -> ids.add((long) index));
        return ids.stream().sorted().toList();
    }

    private static List<Long> wayIds(Path file, String key) throws IOException {
        List<Long> ids = new ArrayList<>();
        OsmPbfReader.readWays(file, key, (id, nodeIds, tags) -> ids.add(id));
        return ids;
    }
}
