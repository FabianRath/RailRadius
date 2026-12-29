package com.railradius.service;

/** Reads what {@link VarInts} writes, for the tests: the server only writes such numbers, the engine reads them. */
final class VarIntReader {

    private static final int PAYLOAD_BITS = 7;
    private static final int PAYLOAD_MASK = (1 << PAYLOAD_BITS) - 1;
    private static final int MORE = 1 << PAYLOAD_BITS;

    private final byte[] bytes;
    private int position;

    VarIntReader(byte[] bytes) {
        this.bytes = bytes;
    }

    static int unzigzag(long code) {
        return (int) (code >>> 1 ^ -(code & 1));
    }

    /** What {@link VarInts#bytes} was given. */
    static int[] numbers(byte[] bytes) {
        IntList numbers = new IntList();
        for (VarIntReader codes = new VarIntReader(bytes); codes.hasNext(); ) numbers.add((int) codes.next());
        return numbers.toArray();
    }

    /** What {@link VarInts#newOrKnown} was given. */
    static int[] readNewOrKnown(byte[] bytes) {
        int[] numbers = numbers(bytes);
        int next = 0;
        for (int i = 0; i < numbers.length; i++) {
            numbers[i] = next - numbers[i];
            if (numbers[i] == next) next++;
        }
        return numbers;
    }

    boolean hasNext() {
        return position < bytes.length;
    }

    long next() {
        long value = 0;
        int shift = 0;
        byte current;
        do {
            if (position == bytes.length) throw new IllegalStateException("Numbers end inside one");
            current = bytes[position++];
            value |= (long) (current & PAYLOAD_MASK) << shift;
            shift += PAYLOAD_BITS;
        } while ((current & MORE) != 0);
        return value;
    }

    /** Throws unless every number was read. */
    void checkAllRead() {
        if (position != bytes.length) throw new IllegalStateException((bytes.length - position) + " bytes left");
    }
}
