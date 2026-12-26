package com.railradius.service;

/** Spreads long keys over the slots of an open-addressing table. */
final class LongHash {

    // 2^64 divided by the golden ratio, odd: neighbouring keys end up far apart
    private static final long MULTIPLIER = 0x9E3779B97F4A7C15L;

    private LongHash() {}

    static int of(long key) {
        long product = key * MULTIPLIER;
        return (int) (product ^ product >>> Integer.SIZE);
    }
}
