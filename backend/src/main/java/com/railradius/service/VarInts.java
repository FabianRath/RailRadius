package com.railradius.service;

import java.util.stream.IntStream;

/**
 * Variable-length unsigned numbers, protobuf's varints ({@link ProtobufWriter}, {@link ProtobufCursor}), and zigzag
 * coding for signed ones (#49): small numbers of either sign take one byte. The browser file codes most of its numbers
 * this way.
 */
final class VarInts {

    private VarInts() {
    }

    /** 0, -1, 1, -2, … as 0, 1, 2, 3, …: every int, as a non-negative long. */
    static long zigzag(int value) {
        long wide = value;
        return wide << 1 ^ wide >> (Long.SIZE - 1);
    }

    /** The non-negative numbers, one after the other. */
    static byte[] bytes(IntStream numbers) {
        Writer codes = new Writer();
        numbers.forEach(codes::add);
        return codes.toArray();
    }

    /**
     * Numbers given out from 0 on as each is first used, such as a trip's stop sequence: 0 stands for the next new one, else how far a known one is
     * below that. Mostly small, as trips next to each other are alike.
     */
    static byte[] newOrKnown(int[] numbers) {
        Writer codes = new Writer();
        int next = 0;
        for (int number : numbers) {
            codes.add(next - number);
            if (number == next) next++;
        }
        return codes.toArray();
    }

    /** Non-negative numbers, one after the other. */
    static final class Writer {

        private final ProtobufWriter bytes = new ProtobufWriter();

        void add(long value) {
            if (value < 0) throw new IllegalArgumentException("Negative: " + value);
            bytes.varint(value);
        }

        byte[] toArray() {
            return bytes.toBytes();
        }
    }
}
