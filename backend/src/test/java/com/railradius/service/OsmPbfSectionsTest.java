package com.railradius.service;

import com.railradius.service.OsmPbfSections.Type;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static com.railradius.service.OsmPbfTestFiles.DATA_BLOB;
import static com.railradius.service.OsmPbfTestFiles.HEADER_BLOB;
import static com.railradius.service.OsmPbfTestFiles.block;
import static com.railradius.service.OsmPbfTestFiles.dense;
import static com.railradius.service.OsmPbfTestFiles.rawBlob;
import static com.railradius.service.OsmPbfTestFiles.relation;
import static com.railradius.service.OsmPbfTestFiles.way;
import static com.railradius.service.OsmPbfTestFiles.zlibBlob;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class OsmPbfSectionsTest {

    // A few small blocks per chunk, so that 100 blocks are far beyond the distance walked from block to block; every
    // ninth block is larger than a chunk
    private static final int CHUNK_BYTES = 256;
    private static final int LARGE_BLOCK_EVERY = 9;
    // Looks like the start of a block header, but stands in the middle of a block
    private static final String FALSE_HEADER = "\0\0\0\u000e\n\u0007OSMData\u0018\u0005";

    @TempDir
    Path tempDir;

    @Test
    void everyTypeIsFoundWhereverItsBlocksBegin() throws IOException {
        int[] blockCounts = {0, 1, 7, 100};
        for (int nodes : blockCounts) {
            for (int ways : blockCounts) {
                for (int relations : blockCounts) {
                    Path file = write(nodes, ways, relations);
                    assertThat(groupCounts(file)).as("%d, %d and %d blocks", nodes, ways, relations)
                            .isEqualTo(List.of(nodes, ways, relations));
                }
            }
        }
    }

    @Test
    void aBlockThatCannotBeDecodedFailsTheRead() throws IOException {
        try (OsmPbfSections sections = new OsmPbfSections(write(1, 1, 1), CHUNK_BYTES)) {
            assertThatThrownBy(() -> sections.each(Type.NODE, block -> {
                throw new IllegalStateException("broken");
            }, done -> { })).isInstanceOf(IOException.class).hasMessage("Reading a block failed");
        }
    }

    /** How many blocks each type's read hands over; one of another type would fail it. */
    private static List<Integer> groupCounts(Path file) throws IOException {
        List<Integer> counts = new ArrayList<>();
        try (OsmPbfSections sections = new OsmPbfSections(file, CHUNK_BYTES)) {
            for (Type type : Type.values()) {
                List<Integer> groups = new ArrayList<>();
                sections.each(type, OsmPbfBlock::groupCount, groups::add);
                counts.add(groups.size());
            }
        }
        return counts;
    }

    private Path write(int nodes, int ways, int relations) throws IOException {
        List<byte[]> blobs = new ArrayList<>(List.of(zlibBlob(HEADER_BLOB, OsmPbfTestFiles.sortedHeader())));
        for (int b = 0; b < nodes; b++) blobs.add(blob(b, dense(new long[] {b}, new long[] {b}, new long[] {b})));
        for (int b = 0; b < ways; b++) blobs.add(blob(b, way(b, 1, 1, b)));
        for (int b = 0; b < relations; b++) {
            blobs.add(blob(b, relation(b, new int[] {1}, new int[] {1}, new int[] {1}, new long[] {b}, new int[] {1})));
        }
        return OsmPbfTestFiles.write(tempDir.resolve("sections.osm.pbf"), blobs.toArray(byte[][]::new));
    }

    private static byte[] blob(int number, byte[] group) {
        String filler = number % LARGE_BLOCK_EVERY == 0 ? "x".repeat(2 * CHUNK_BYTES) : "";
        return rawBlob(DATA_BLOB, block(List.of("", FALSE_HEADER, filler), group));
    }
}
