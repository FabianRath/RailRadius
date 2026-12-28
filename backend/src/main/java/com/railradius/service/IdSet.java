package com.railradius.service;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/** Sorted OSM IDs: 8 bytes each, where a bit set over all of the planet's node IDs would take 1.7 GB. */
final class IdSet {

    private final long[] ids;

    private IdSet(long[] ids) {
        this.ids = ids;
    }

    /** Collects IDs in any order, with repeats. */
    static final class Builder {
        private static final int PIECE = 1 << 20;

        private final List<long[]> full = new ArrayList<>();
        private long[] piece = new long[PIECE];
        private int count;

        void add(long id) {
            // Only in files of editors before the upload; osmium takes the number without its sign
            if (id < 0) throw new IllegalStateException("A reference to a negative ID: " + id);
            if (count == PIECE) {
                full.add(piece);
                piece = new long[PIECE];
                count = 0;
            }
            piece[count++] = id;
        }

        /** Ends the collection, whose memory is freed on the way. */
        IdSet build() {
            long[] all = new long[full.size() * PIECE + count];
            for (int i = 0; i < full.size(); i++) System.arraycopy(full.set(i, null), 0, all, i * PIECE, PIECE);
            System.arraycopy(piece, 0, all, full.size() * PIECE, count);
            full.clear();
            piece = null;
            Arrays.parallelSort(all);
            int distinct = 0;
            for (int i = 0; i < all.length; i++) {
                if (i == 0 || all[i] != all[i - 1]) all[distinct++] = all[i];
            }
            return new IdSet(Arrays.copyOf(all, distinct));
        }
    }

    int size() {
        return ids.length;
    }

    long get(int index) {
        return ids[index];
    }

    /** The index of the first ID that is not smaller; the size when all are. */
    int firstFrom(long id) {
        int index = Arrays.binarySearch(ids, id);
        return index < 0 ? -index - 1 : index;
    }

    /** Looks up rising IDs, such as a file's, by walking along. */
    final class Walk {
        private int at = -1;

        boolean contains(long id) {
            if (at < 0) at = firstFrom(id);
            while (at < ids.length && ids[at] < id) at++;
            return at < ids.length && ids[at] == id;
        }
    }
}
