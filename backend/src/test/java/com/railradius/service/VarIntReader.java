package com.railradius.service;

/** Decodes what {@link VarInts} writes, for the tests: the server only writes the browser file's numbers. */
final class VarIntReader {

    private VarIntReader() {
    }

    static int unzigzag(long code) {
        return (int) (code >>> 1 ^ -(code & 1));
    }

    /** What {@link VarInts#bytes} was given. */
    static int[] numbers(byte[] bytes) {
        IntList numbers = new IntList();
        for (VarInts.Reader codes = new VarInts.Reader(bytes); codes.hasNext(); ) numbers.add((int) codes.next());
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

    /** Throws unless every number was read. */
    static void checkAllRead(VarInts.Reader codes) {
        if (codes.hasNext()) throw new IllegalStateException("Numbers left unread");
    }
}
