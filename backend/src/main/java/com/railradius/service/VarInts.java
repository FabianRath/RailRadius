package com.railradius.service;

import java.util.Arrays;
import java.util.stream.IntStream;

/**
 * Variable-length unsigned numbers, 7 bits per byte with the high bit set on all but the last, and zigzag coding for
 * signed ones (#49): small numbers of either sign take one byte. The browser file codes most of its numbers this way.
 */
final class VarInts {

    private static final int PAYLOAD_BITS = 7;
    private static final int PAYLOAD_MASK = (1 << PAYLOAD_BITS) - 1;
    private static final int MORE = 1 << PAYLOAD_BITS;
    private static final int INITIAL_CAPACITY = 64;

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
     * Numbers given out from 0 on as each is first used: 0 stands for the next new one, else how far a known one is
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

    /** A growing byte array of numbers. */
    static final class Writer {

        private byte[] bytes = new byte[INITIAL_CAPACITY];
        private int size;

        /** Adds a non-negative number. */
        void add(long value) {
            if (value < 0) throw new IllegalArgumentException("Negative: " + value);
            long rest = value;
            while (rest >= MORE) {
                append((byte) (rest & PAYLOAD_MASK | MORE));
                rest >>>= PAYLOAD_BITS;
            }
            append((byte) rest);
        }

        byte[] toArray() {
            return Arrays.copyOf(bytes, size);
        }

        private void append(byte value) {
            if (size == bytes.length) bytes = Arrays.copyOf(bytes, size * 2);
            bytes[size++] = value;
        }
    }
}
