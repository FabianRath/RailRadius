package com.railradius.service;

import java.io.IOException;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Collection;

/**
 * OSM nodes by ascending ID with their positions in 1e-7 degrees, filled from one or more extracts: arrays, as the
 * track of the world has tens of millions of nodes.
 */
record NodePositions(long[] nodeIds, int[] latE7, int[] lonE7, boolean[] found) {

    /** Every node of the lists once, none found yet. */
    static NodePositions of(Collection<long[]> nodeIdLists) {
        long[] nodeIds = new long[nodeIdLists.stream().mapToInt(ids -> ids.length).sum()];
        int count = 0;
        for (long[] ids : nodeIdLists) {
            System.arraycopy(ids, 0, nodeIds, count, ids.length);
            count += ids.length;
        }
        nodeIds = distinctSorted(nodeIds);
        return new NodePositions(nodeIds, new int[nodeIds.length], new int[nodeIds.length],
                new boolean[nodeIds.length]);
    }

    /** The values once each, ascending; the array given is sorted. */
    static long[] distinctSorted(long[] values) {
        Arrays.parallelSort(values);
        int count = 0;
        for (long value : values) {
            if (count == 0 || values[count - 1] != value) values[count++] = value;
        }
        return Arrays.copyOf(values, count);
    }

    /** Fills in the nodes that the extract has, over what an extract before it had. */
    void read(Path extract) throws IOException {
        // Each node is once in an extract, so no two threads write the same place
        OsmPbfReader.readPositions(extract, nodeIds, (index, lat, lon) -> {
            latE7[index] = lat;
            lonE7[index] = lon;
            found[index] = true;
        });
    }

    /** Fills in the nodes found in the other, over what is there already. All of the other's nodes are among these. */
    void fillFrom(NodePositions other) {
        int index = 0;
        for (int o = 0; o < other.nodeIds.length; o++) {
            while (nodeIds[index] < other.nodeIds[o]) index++;
            if (!other.found[o]) continue;
            latE7[index] = other.latE7[o];
            lonE7[index] = other.lonE7[o];
            found[index] = true;
        }
    }

    /** Those of these nodes that are on the lists. */
    NodePositions only(Collection<long[]> nodeIdLists) {
        NodePositions some = of(nodeIdLists);
        int index = 0;
        for (int s = 0; s < some.nodeIds.length; s++) {
            while (nodeIds[index] < some.nodeIds[s]) index++;
            some.latE7[s] = latE7[index];
            some.lonE7[s] = lonE7[index];
            some.found[s] = found[index];
        }
        return some;
    }

    /** Negative if no extract has the node. */
    int indexOf(long nodeId) {
        int index = Arrays.binarySearch(nodeIds, nodeId);
        return index >= 0 && found[index] ? index : -1;
    }
}
