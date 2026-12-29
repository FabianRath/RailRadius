package com.railradius.service;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.stream.LongStream;

import static com.railradius.service.OsmPbfTestFiles.DATA_BLOB;
import static com.railradius.service.OsmPbfTestFiles.HEADER_BLOB;
import static com.railradius.service.OsmPbfTestFiles.block;
import static com.railradius.service.OsmPbfTestFiles.concat;
import static com.railradius.service.OsmPbfTestFiles.dense;
import static com.railradius.service.OsmPbfTestFiles.rawBlob;
import static com.railradius.service.OsmPbfTestFiles.relation;
import static com.railradius.service.OsmPbfTestFiles.sortedHeader;
import static com.railradius.service.OsmPbfTestFiles.way;
import static com.railradius.service.OsmPbfTestFiles.zlibBlob;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class OsmPbfReaderTest {

    // Many more blocks than are inflated at once, every seventh one large, so the blocks inflate out of file order
    private static final int BLOCK_COUNT = 300;
    private static final int LARGE_BLOCK_EVERY = 7, LARGE_BLOCK_NODES = 20_000, SMALL_BLOCK_NODES = 30;
    // Every fifth block has no railway in its string table, every eleventh is stored raw
    private static final int NO_RAILWAY_EVERY = 5, RAW_BLOCK_EVERY = 11;
    private static final long IDS_PER_BLOCK = 100_000;
    private static final List<String> STRINGS = List.of("", "railway", "rail", "highway", "primary");
    private static final List<String> STRINGS_WITHOUT_RAILWAY = List.of("", "highway", "primary");
    private static final int RAILWAY = 1, RAIL = 2, HIGHWAY = 3, PRIMARY = 4;
    private static final byte[] ZLIB_HEADER = {0x78, (byte) 0x9c};

    @TempDir
    Path tempDir;

    @Test
    void everyWantedNodeOfManyBlocksIsFoundAndNoOther() throws IOException {
        List<Node> expected = new ArrayList<>();
        for (int b = 0; b < BLOCK_COUNT; b++) {
            // Not every node, and a block without a wanted one
            for (long id : nodeIds(b)) if (b != 5 && id % 3 == 0) expected.add(new Node(id, latE7(id), lonE7(id)));
        }
        long missing = BLOCK_COUNT * IDS_PER_BLOCK;
        long[] wanted = LongStream.concat(expected.stream().mapToLong(Node::id), LongStream.of(missing)).toArray();
        Queue<Node> found = new ConcurrentLinkedQueue<>();

        OsmPbfReader.readPositions(manyBlocks(), wanted,
                (index, lat, lon) -> found.add(new Node(wanted[index], lat, lon)));

        // Sorted: containsExactlyInAnyOrder is quadratic, which takes seconds for this many nodes
        assertThat(found.stream().sorted(Comparator.comparingLong(Node::id)).toList()).isEqualTo(expected);
    }

    @Test
    void eachReaderFindsItsElementsInASortedFileOfSeveralBlocks() throws IOException {
        List<String> strings = List.of("", "railway", "rail", "route", "train");
        byte[] nodes = block(strings, dense(new long[] {1, 2}, new long[] {470_000_000, 471_000_000},
                new long[] {160_000_000, 161_000_000}));
        byte[] moreNodes = block(strings, dense(new long[] {3}, new long[] {472_000_000}, new long[] {162_000_000}));
        byte[] ways = block(strings, way(10, 1, 2, 1, 2), way(11, 1, 2, 2, 3));
        byte[] relations = block(strings, relation(20, new int[] {3}, new int[] {4}, new int[] {0}, new long[] {10},
                new int[] {1}));
        Path file = OsmPbfTestFiles.write(tempDir.resolve("sorted.osm.pbf"),
                zlibBlob(HEADER_BLOB, sortedHeader()), zlibBlob(DATA_BLOB, nodes), zlibBlob(DATA_BLOB, moreNodes),
                zlibBlob(DATA_BLOB, ways), zlibBlob(DATA_BLOB, relations));
        Queue<Integer> positions = new ConcurrentLinkedQueue<>();
        List<Long> wayIds = new ArrayList<>();
        List<Map<String, String>> relationTags = new ArrayList<>();

        OsmPbfReader.readPositions(file, new long[] {1, 2, 3}, (index, lat, lon) -> positions.add(index));
        OsmPbfReader.readWays(file, "railway", (id, nodeIds, tags) -> wayIds.add(id));
        OsmPbfReader.readRelations(file, "route", "train", (members, tags) -> relationTags.add(tags));

        assertThat(positions).containsExactlyInAnyOrder(0, 1, 2);
        assertThat(wayIds).containsExactly(10L, 11L);
        assertThat(relationTags).containsExactly(Map.of("route", "train"));
    }

    @Test
    void aFileThatSaysItIsSortedButIsNotFailsTheRead() throws IOException {
        List<String> strings = List.of("", "railway", "rail");
        byte[] nodes = block(strings, dense(new long[] {1}, new long[] {470_000_000}, new long[] {160_000_000}));
        byte[] ways = block(strings, way(10, 1, 2, 1));
        Path file = OsmPbfTestFiles.write(tempDir.resolve("unsorted.osm.pbf"), zlibBlob(HEADER_BLOB, sortedHeader()),
                zlibBlob(DATA_BLOB, nodes), zlibBlob(DATA_BLOB, ways), zlibBlob(DATA_BLOB, nodes),
                zlibBlob(DATA_BLOB, ways));

        assertThatThrownBy(() -> {
            OsmPbfReader.readPositions(file, new long[] {1}, (index, lat, lon) -> { });
            OsmPbfReader.readWays(file, "railway", (id, nodeIds, tags) -> { });
        }).isInstanceOf(IOException.class);
    }

    @Test
    void waysWithTheKeyArriveInFileOrderAcrossManyBlocks() throws IOException {
        List<Way> ways = new ArrayList<>();

        OsmPbfReader.readWays(manyBlocks(), "railway",
                (id, nodeIds, tags) -> ways.add(new Way(id, Arrays.stream(nodeIds).boxed().toList(), tags)));

        List<Way> expected = new ArrayList<>();
        for (int b = 0; b < BLOCK_COUNT; b++) {
            if (b % NO_RAILWAY_EVERY == 0) continue;
            long[] ids = nodeIds(b);
            expected.add(new Way(1, List.of(ids[0], ids[1], ids[2]), Map.of("railway", "rail")));
            expected.add(new Way(3, List.of(ids[2], ids[0]), Map.of("railway", "rail", "highway", "primary")));
        }
        assertThat(ways).containsExactlyElementsOf(expected);
    }

    @Test
    void taggedNodesArriveWithTheirTagsAndUntaggedOnesAreSkipped() throws IOException {
        List<String> strings = List.of("", "railway", "station", "name", "Teststadt", "place", "town");
        byte[] nodes = dense(new long[] {7, 8, 9}, new long[] {477_000_000, 478_000_000, 479_000_000},
                new long[] {167_000_000, 168_000_000, 169_000_000}, new int[] {1, 2, 3, 4, 0, 0, 5, 6, 3, 4, 0});
        Path file = OsmPbfTestFiles.write(tempDir.resolve("tagged.osm.pbf"), zlibBlob(HEADER_BLOB, sortedHeader()),
                zlibBlob(DATA_BLOB, block(strings, nodes)));
        List<TaggedNode> tagged = new ArrayList<>();

        OsmPbfReader.readTaggedNodes(file, (id, lat, lon, tags) -> tagged.add(new TaggedNode(id, lat, lon, tags)));

        assertThat(tagged).containsExactly(
                new TaggedNode(7, 477_000_000, 167_000_000, Map.of("railway", "station", "name", "Teststadt")),
                new TaggedNode(9, 479_000_000, 169_000_000, Map.of("place", "town", "name", "Teststadt")));
    }

    @Test
    void relationsWithTheTagArriveWithTheirMembersInOrder() throws IOException {
        List<String> strings = List.of("", "route", "train", "bus", "name", "Testbahn", "stop", "type");
        byte[] relations = concat(
                relation(20, new int[] {1, 4}, new int[] {2, 5}, new int[] {6, 0, 0},
                        new long[] {7, 10, 11}, new int[] {0, 1, 1}),
                relation(21, new int[] {1}, new int[] {3}, new int[] {0}, new long[] {12}, new int[] {1}),
                relation(22, new int[] {7}, new int[] {2}, new int[] {0}, new long[] {13}, new int[] {1}),
                relation(23, new int[] {1}, new int[] {2}, new int[] {0}, new long[] {30}, new int[] {2}));
        Path file = OsmPbfTestFiles.write(tempDir.resolve("relations.osm.pbf"), zlibBlob(HEADER_BLOB, sortedHeader()),
                zlibBlob(DATA_BLOB, block(strings, relations)));
        List<List<OsmPbfReader.Member>> members = new ArrayList<>();
        List<Map<String, String>> tags = new ArrayList<>();

        OsmPbfReader.readRelations(file, "route", "train", (relationMembers, relationTags) -> {
            members.add(relationMembers);
            tags.add(relationTags);
        });

        assertThat(members).containsExactly(
                List.of(new OsmPbfReader.Member(OsmPbfSections.Type.NODE, 7, "stop"),
                        new OsmPbfReader.Member(OsmPbfSections.Type.WAY, 10, ""),
                        new OsmPbfReader.Member(OsmPbfSections.Type.WAY, 11, "")),
                List.of(new OsmPbfReader.Member(OsmPbfSections.Type.RELATION, 30, "")));
        assertThat(tags).containsExactly(Map.of("route", "train", "name", "Testbahn"), Map.of("route", "train"));
    }

    @Test
    void aBlockThatIsNoZlibDataFailsTheRead() throws IOException {
        byte[] broken = nodeBlob(LARGE_BLOCK_EVERY);
        int zlibStart = zlibHeaderAt(broken);
        broken[zlibStart] = 0;
        broken[zlibStart + 1] = 0;
        Path file = OsmPbfTestFiles.write(tempDir.resolve("broken.osm.pbf"), zlibBlob(HEADER_BLOB, sortedHeader()),
                nodeBlob(1), broken, nodeBlob(2));

        assertThatThrownBy(() -> OsmPbfReader.readPositions(file, new long[] {1}, (index, lat, lon) -> { }))
                .isInstanceOf(IOException.class);
    }

    // The number the file is cut off in must not go on in what a larger block before left in memory
    @Test
    void aBlockCutOffInANumberFailsTheRead() throws IOException {
        byte[] ways = block(STRINGS, way(1, RAILWAY, RAIL, 1, 2), way(2, RAILWAY, RAIL, 1, 2),
                way(3, RAILWAY, RAIL, 1, 2));
        byte[] cutOff = concat(block(STRINGS, way(4, RAILWAY, RAIL, 1, 2)), new byte[] {(byte) 0x80});
        Path file = OsmPbfTestFiles.write(tempDir.resolve("cut-off.osm.pbf"), zlibBlob(HEADER_BLOB, sortedHeader()),
                rawBlob(DATA_BLOB, ways), rawBlob(DATA_BLOB, cutOff));

        assertThatThrownBy(() -> OsmPbfReader.readWays(file, "railway", (id, nodeIds, tags) -> { }))
                .isInstanceOf(IndexOutOfBoundsException.class);
    }

    /**
     * A header, then {@link #BLOCK_COUNT} blocks of nodes and as many of ways. Node block b holds dense nodes
     * b * 100000 onward; way block b a railway over its first three nodes, a road, and a road that is also a railway;
     * a way block without railway in its strings holds two roads instead.
     */
    private Path manyBlocks() throws IOException {
        byte[][] blobs = new byte[2 * BLOCK_COUNT + 1][];
        blobs[0] = zlibBlob(HEADER_BLOB, sortedHeader());
        for (int b = 0; b < BLOCK_COUNT; b++) {
            blobs[b + 1] = nodeBlob(b);
            blobs[BLOCK_COUNT + b + 1] = wayBlob(b);
        }
        return OsmPbfTestFiles.write(tempDir.resolve("many.osm.pbf"), blobs);
    }

    private static byte[] nodeBlob(int b) {
        long[] ids = nodeIds(b);
        return blob(b, block(STRINGS, dense(ids, LongStream.of(ids).map(id -> latE7(id)).toArray(),
                LongStream.of(ids).map(id -> lonE7(id)).toArray())));
    }

    private static byte[] wayBlob(int b) {
        long[] ids = nodeIds(b);
        if (b % NO_RAILWAY_EVERY == 0) {
            byte[] roads = concat(way(1, 1, 2, ids[0], ids[1]), way(2, 1, 2, ids[1]));
            return blob(b, block(STRINGS_WITHOUT_RAILWAY, roads));
        }
        byte[] ways = concat(way(1, RAILWAY, RAIL, ids[0], ids[1], ids[2]), way(2, HIGHWAY, PRIMARY, ids[1]),
                way(3, new int[] {RAILWAY, HIGHWAY}, new int[] {RAIL, PRIMARY}, ids[2], ids[0]));
        return blob(b, block(STRINGS, ways));
    }

    private static byte[] blob(int b, byte[] data) {
        return b % RAW_BLOCK_EVERY == 0 ? rawBlob(DATA_BLOB, data) : zlibBlob(DATA_BLOB, data);
    }

    /** Where the zlib stream starts: its header at the default compression level. */
    private static int zlibHeaderAt(byte[] blob) {
        for (int i = 0; i + 1 < blob.length; i++) {
            if (blob[i] == ZLIB_HEADER[0] && blob[i + 1] == ZLIB_HEADER[1]) return i;
        }
        throw new IllegalStateException("No zlib header");
    }

    private static long[] nodeIds(int b) {
        int count = b % LARGE_BLOCK_EVERY == 0 ? LARGE_BLOCK_NODES : SMALL_BLOCK_NODES;
        return LongStream.range(0, count).map(i -> b * IDS_PER_BLOCK + i).toArray();
    }

    private static int latE7(long id) {
        return (int) (470_000_000 + id % 10_000_000);
    }

    private static int lonE7(long id) {
        return (int) (160_000_000 - id % 30_000_000);
    }

    private record Node(long id, int latE7, int lonE7) {
    }

    private record TaggedNode(long id, int latE7, int lonE7, Map<String, String> tags) {
    }

    private record Way(long id, List<Long> nodeIds, Map<String, String> tags) {
    }
}
