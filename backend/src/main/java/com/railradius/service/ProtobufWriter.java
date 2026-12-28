package com.railradius.service;

import java.util.Arrays;

/** Builds a protobuf message in a growing byte array, the counterpart of {@link ProtobufCursor}. */
final class ProtobufWriter {

    private static final int WIRE_TYPE_BITS = 3;
    private static final int LENGTH_DELIMITED = 2;
    private static final int MAX_VARINT_BYTES = 10;
    private static final int INITIAL_BYTES = 64;

    private byte[] buffer = new byte[INITIAL_BYTES];
    private int size;

    int size() {
        return size;
    }

    byte[] toBytes() {
        return Arrays.copyOf(buffer, size);
    }

    /** One value of a packed list, without a field number. */
    void varint(long value) {
        ensure(MAX_VARINT_BYTES);
        long rest = value;
        while ((rest & ~0x7fL) != 0) {
            buffer[size++] = (byte) (rest & 0x7f | 0x80);
            rest >>>= 7;
        }
        buffer[size++] = (byte) rest;
    }

    /** One zigzag-encoded value of a packed list (sint32 and sint64). */
    void signedVarint(long value) {
        varint(value << 1 ^ value >> 63);
    }

    void varintField(int field, long value) {
        varint((long) field << WIRE_TYPE_BITS);
        varint(value);
    }

    void bytesField(int field, byte[] value) {
        bytesField(field, value, value.length);
    }

    void bytesField(int field, byte[] value, int length) {
        varint((long) field << WIRE_TYPE_BITS | LENGTH_DELIMITED);
        varint(length);
        ensure(length);
        System.arraycopy(value, 0, buffer, size, length);
        size += length;
    }

    /** A nested message, always written, also when empty. */
    void messageField(int field, ProtobufWriter message) {
        bytesField(field, message.buffer, message.size);
    }

    /** A packed list, left out when empty. */
    void packedField(int field, ProtobufWriter values) {
        if (values.size > 0) messageField(field, values);
    }

    /** The other message's fields after this one's. */
    void append(ProtobufWriter fields) {
        ensure(fields.size);
        System.arraycopy(fields.buffer, 0, buffer, size, fields.size);
        size += fields.size;
    }

    private void ensure(int more) {
        if (size + more > buffer.length) buffer = Arrays.copyOf(buffer, Math.max(size + more, buffer.length * 2));
    }
}
