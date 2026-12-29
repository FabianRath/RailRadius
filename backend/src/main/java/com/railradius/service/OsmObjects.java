package com.railradius.service;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;

/** OpenStreetMap objects with all their data, as {@link OsmExtractFilter} copies them from one file to another. */
final class OsmObjects {

    private OsmObjects() {
    }

    /** A string as its UTF-8 bytes, which are copied from block to block; decoded only when a String is asked for. */
    static final class Text {
        private final byte[] bytes;
        private final int hash;
        private String decoded;

        Text(byte[] bytes) {
            this.bytes = bytes;
            this.hash = Arrays.hashCode(bytes);
        }

        byte[] bytes() {
            return bytes;
        }

        /** Decoded once: a block's texts are shared by its objects, and tags repeat. Read by one thread. */
        @Override
        public String toString() {
            if (decoded == null) decoded = new String(bytes, StandardCharsets.UTF_8);
            return decoded;
        }

        @Override
        public boolean equals(Object other) {
            return this == other || other instanceof Text text && hash == text.hash && Arrays.equals(bytes, text.bytes);
        }

        @Override
        public int hashCode() {
            return hash;
        }
    }

    /** Who changed the object last, and when. */
    record Info(int version, long timestampSeconds, long changeset, int userId, Text user) {}

    /** Tags are keys and values in turn; the position is in 1e-7 degrees. */
    record Node(long id, Info info, long latE7, long lonE7, Text[] tags) {}

    record Way(long id, Info info, Text[] tags, long[] nodeIds) {}

    /** Member types are the format's numbers, the ordinals of {@link OsmPbfSections.Type}. */
    record Relation(long id, Info info, Text[] tags, Text[] roles, long[] memberIds, int[] memberTypes) {}
}
