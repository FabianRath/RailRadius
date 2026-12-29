package com.railradius.service;

import java.util.Arrays;

/**
 * Reads the fields of one protobuf message, or the values of one packed list, in a byte array, in order, for the OSM
 * extract reader (#110) and {@link PmTiles}' directories. Only the wire types an .osm.pbf file uses: varints, 64- and
 * 32-bit values and length-delimited fields. One cursor is opened on message after message, as a planet's extract
 * holds billions.
 */
final class ProtobufCursor {

    private static final int VARINT = 0;
    private static final int FIXED64 = 1;
    private static final int LENGTH_DELIMITED = 2;
    private static final int FIXED32 = 5;
    private static final int WIRE_TYPE_BITS = 3;
    private static final int WIRE_TYPE_MASK = 7;
    private static final byte[] NOTHING = {};

    private byte[] buffer = NOTHING;
    private int start;
    private int position;
    private int end;
    private int tag;

    /** A closed cursor, which holds nothing until it is opened. */
    ProtobufCursor() {
    }

    ProtobufCursor(byte[] buffer) {
        at(buffer, 0, buffer.length);
    }

    /** Opens the bytes from start up to end. */
    ProtobufCursor at(byte[] bytes, int from, int to) {
        buffer = bytes;
        start = from;
        position = from;
        end = to;
        return this;
    }

    /** Empties the cursor, for an object that lacks the field. */
    void close() {
        at(NOTHING, 0, 0);
    }

    /** Goes back to the start of the message or list. */
    void rewind() {
        position = start;
    }

    /** Moves to the next field; false at the end of the message. */
    boolean next() {
        if (position >= end) return false;
        tag = (int) varint();
        return true;
    }

    int field() {
        return tag >>> WIRE_TYPE_BITS;
    }

    boolean hasMore() {
        return position < end;
    }

    long varint() {
        byte b = buffer[position++];
        // Most values are deltas and string numbers of one byte
        if (b >= 0) return b;
        long value = b & 0x7f;
        for (int shift = 7; ; shift += 7) {
            b = buffer[position++];
            value |= (long) (b & 0x7f) << shift;
            if (b >= 0) return value;
        }
    }

    /** A zigzag-encoded signed varint (protobuf's sint32 and sint64). */
    long signedVarint() {
        long raw = varint();
        return (raw >>> 1) ^ -(raw & 1);
    }

    /** Opens the current length-delimited field, a nested message or a packed list, in another cursor. */
    ProtobufCursor open(ProtobufCursor nested) {
        int length = (int) varint();
        nested.at(buffer, position, position + length);
        position += length;
        return nested;
    }

    byte[] bytes() {
        int length = (int) varint();
        byte[] value = Arrays.copyOfRange(buffer, position, position + length);
        position += length;
        return value;
    }

    /** Where the opened bytes begin and end in their array, for what is read from there again later. */
    int start() {
        return start;
    }

    int end() {
        return end;
    }

    void skip() {
        switch (tag & WIRE_TYPE_MASK) {
            case VARINT -> varint();
            case FIXED64 -> position += Long.BYTES;
            case LENGTH_DELIMITED -> {
                // Read first: `position += varint()` would add the length to the position from before it was read
                int length = (int) varint();
                position += length;
            }
            case FIXED32 -> position += Integer.BYTES;
            default -> throw new IllegalStateException("Unsupported protobuf wire type " + (tag & WIRE_TYPE_MASK));
        }
    }
}
