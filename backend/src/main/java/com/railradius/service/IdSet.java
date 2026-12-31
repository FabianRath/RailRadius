package com.railradius.service;

import java.util.Arrays;

/**
 * OSM IDs as bits, in pieces of 64 KB that exist only where an ID is (larger ones would each fill a heap region): at
 * most 1.7 GB, when they lie all over the planet's nodes. The base map's copy keeps about a billion nodes (#479),
 * which as sorted numbers would take 8 GB, and 16 while they are sorted.
 */
final class IdSet {

    private static final int PIECE_BITS = 19;
    private static final int PIECE_LONGS = 1 << (PIECE_BITS - Long.numberOfTrailingZeros(Long.SIZE));

    private final long[][] pieces;

    private IdSet(long[][] pieces) {
        this.pieces = pieces;
    }

    /** Collects IDs in any order, with repeats. */
    static final class Builder {
        private long[][] pieces = new long[0][];

        void add(long id) {
            // Only in files of editors before the upload; osmium takes the number without its sign
            if (id < 0) throw new IllegalStateException("A reference to a negative ID: " + id);
            int piece = (int) (id >>> PIECE_BITS);
            if (piece >= pieces.length) pieces = Arrays.copyOf(pieces, piece + piece / 4 + 1);
            if (pieces[piece] == null) pieces[piece] = new long[PIECE_LONGS];
            pieces[piece][word(id)] |= 1L << id;
        }

        IdSet build() {
            return new IdSet(pieces);
        }
    }

    boolean isEmpty() {
        return pieces.length == 0;
    }

    boolean contains(long id) {
        int piece = (int) (id >>> PIECE_BITS);
        return piece < pieces.length && pieces[piece] != null && (pieces[piece][word(id)] & 1L << id) != 0;
    }

    private static int word(long id) {
        return (int) (id >>> Integer.numberOfTrailingZeros(Long.SIZE)) & PIECE_LONGS - 1;
    }
}
