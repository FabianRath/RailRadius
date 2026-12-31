package com.railradius.service;

import java.util.Arrays;
import java.util.BitSet;
import java.util.stream.IntStream;

/**
 * The days a GTFS service runs, as a bitset over epoch days: bit j of {@code words[i]} is epoch day
 * {@code (firstWord + i) * 64 + j}. The search sees only the days within its horizon ({@link SearchHorizon}); these
 * days are all the feed's, for the days shown for a journey and for the rare-train rule.
 */
public record ServiceDays(int firstWord, long[] words) {

    /** For trips whose feed has no calendar or whose service is not in it. Compared by identity. */
    static final ServiceDays EVERY_DAY = new ServiceDays(0, new long[0]);

    /** After every day. */
    static final int NO_DAY = Integer.MAX_VALUE;

    private static final int DAYS_PER_WORD = Long.SIZE;

    /** The days of {@code bits}, where bit i is epoch day {@code baseDay + i}. */
    static ServiceDays of(BitSet bits, int baseDay) {
        if (bits.isEmpty()) return new ServiceDays(0, new long[0]);
        int firstWord = Math.floorDiv(baseDay + bits.nextSetBit(0), DAYS_PER_WORD);
        int lastWord = Math.floorDiv(baseDay + bits.length() - 1, DAYS_PER_WORD);
        long[] words = new long[lastWord - firstWord + 1];
        for (int i = bits.nextSetBit(0); i >= 0; i = bits.nextSetBit(i + 1)) {
            int day = baseDay + i;
            words[Math.floorDiv(day, DAYS_PER_WORD) - firstWord] |= 1L << Math.floorMod(day, DAYS_PER_WORD);
        }
        return new ServiceDays(firstWord, words);
    }

    /**
     * The days of this service on which {@code later} runs {@code dayShift} days later, or earlier if it is negative.
     * {@link #EVERY_DAY} on either side keeps the other side's days.
     */
    ServiceDays intersect(ServiceDays later, int dayShift) {
        if (later == EVERY_DAY) return this;
        if (this == EVERY_DAY) return later.movedBack(dayShift);
        long[] result = new long[words.length];
        for (int i = 0; i < words.length; i++) {
            result[i] = words[i] & later.wordMovedBack(firstWord + i, dayShift);
        }
        return trimmed(firstWord, result);
    }

    /** The days on which this service or {@code other} runs. */
    ServiceDays union(ServiceDays other) {
        if (this == EVERY_DAY || other == EVERY_DAY) return EVERY_DAY;
        if (other.words.length == 0) return this;
        if (words.length == 0) return other;
        int first = Math.min(firstWord, other.firstWord);
        int last = Math.max(firstWord + words.length, other.firstWord + other.words.length);
        long[] result = new long[last - first];
        for (int i = 0; i < result.length; i++) {
            result[i] = wordAt(first + i) | other.wordAt(first + i);
        }
        return new ServiceDays(first, result);
    }

    /** The days from {@code epochDay} on; {@link #EVERY_DAY} stays as it is. */
    ServiceDays from(int epochDay) {
        if (this == EVERY_DAY) return this;
        int firstKeptWord = Math.floorDiv(epochDay, DAYS_PER_WORD) - firstWord;
        if (firstKeptWord < 0) return this;
        long[] result = words.clone();
        Arrays.fill(result, 0, Math.min(firstKeptWord, result.length), 0L);
        if (firstKeptWord < result.length) result[firstKeptWord] &= -1L << Math.floorMod(epochDay, DAYS_PER_WORD);
        return trimmed(firstWord, result);
    }

    /** The days before {@code epochDay}; {@link #EVERY_DAY} stays as it is. */
    ServiceDays before(int epochDay) {
        if (this == EVERY_DAY) return this;
        int cutWord = Math.floorDiv(epochDay, DAYS_PER_WORD) - firstWord;
        if (cutWord >= words.length) return this;
        long[] result = words.clone();
        Arrays.fill(result, Math.max(cutWord + 1, 0), result.length, 0L);
        if (cutWord >= 0) result[cutWord] &= (1L << Math.floorMod(epochDay, DAYS_PER_WORD)) - 1;
        return trimmed(firstWord, result);
    }

    /** True if this service never runs; {@link #EVERY_DAY} runs on every day. */
    boolean isEmpty() {
        return this != EVERY_DAY && words.length == 0;
    }

    /**
     * Negative if this service runs on the first day that only one of the two has, {@link #EVERY_DAY} before every
     * other; 0 if they have the same days.
     */
    int compareFirstToRun(ServiceDays other) {
        if (this == EVERY_DAY || other == EVERY_DAY) return Boolean.compare(other == EVERY_DAY, this == EVERY_DAY);
        int end = Math.max(firstWord + words.length, other.firstWord + other.words.length);
        for (int word = Math.min(firstWord, other.firstWord); word < end; word++) {
            long onlyInOne = wordAt(word) ^ other.wordAt(word);
            if (onlyInOne != 0) return (wordAt(word) & Long.lowestOneBit(onlyInOne)) != 0 ? -1 : 1;
        }
        return 0;
    }

    /** The number of days it runs; 0 for {@link #EVERY_DAY}. */
    int dayCount() {
        int count = 0;
        for (long word : words) count += Long.bitCount(word);
        return count;
    }

    /** {@code from(epochDay).dayCount()} without the new set; 0 for {@link #EVERY_DAY}. */
    int dayCountFrom(int epochDay) {
        int cut = Math.floorDiv(epochDay, DAYS_PER_WORD) - firstWord;
        int count = 0;
        for (int i = Math.max(cut, 0); i < words.length; i++) {
            count += Long.bitCount(i == cut ? words[i] & -1L << Math.floorMod(epochDay, DAYS_PER_WORD) : words[i]);
        }
        return count;
    }

    /** On how many of the {@code days} days from {@code epochDay} on it runs; on all of them for {@link #EVERY_DAY}. */
    int dayCountWithin(int epochDay, int days) {
        return this == EVERY_DAY ? days : from(epochDay).before(epochDay + days).dayCount();
    }

    /** The first day it runs; not defined for an empty service or {@link #EVERY_DAY}. */
    int firstEpochDay() {
        return firstWord * DAYS_PER_WORD + Long.numberOfTrailingZeros(words[0]);
    }

    /** The first day it runs from {@code epochDay} on; {@link #NO_DAY} if there is none, as for {@link #EVERY_DAY}. */
    int nextEpochDay(int epochDay) {
        int day = Math.max(epochDay, firstWord * DAYS_PER_WORD);
        int word = Math.floorDiv(day, DAYS_PER_WORD) - firstWord;
        if (word >= words.length) return NO_DAY;
        long rest = words[word] & -1L << Math.floorMod(day, DAYS_PER_WORD);
        while (rest == 0) {
            if (++word == words.length) return NO_DAY;
            rest = words[word];
        }
        return (firstWord + word) * DAYS_PER_WORD + Long.numberOfTrailingZeros(rest);
    }

    /** The last day it runs; not defined for an empty service or {@link #EVERY_DAY}. */
    int lastEpochDay() {
        int lastWord = words.length - 1;
        return (firstWord + lastWord) * DAYS_PER_WORD + DAYS_PER_WORD - 1 - Long.numberOfLeadingZeros(words[lastWord]);
    }

    /** The epoch days, ascending. Empty for {@link #EVERY_DAY}. */
    IntStream epochDays() {
        return BitSet.valueOf(words).stream().map(bit -> firstWord * DAYS_PER_WORD + bit);
    }

    /** Every day dayShift days earlier, or later if it is negative; {@link #EVERY_DAY} stays as it is. */
    ServiceDays movedBack(int dayShift) {
        if (dayShift == 0 || this == EVERY_DAY) return this;
        // The moved days can reach into one word more
        long[] result = new long[words.length + 1];
        int first = firstWord + Math.floorDiv(-dayShift, DAYS_PER_WORD);
        for (int i = 0; i < result.length; i++) {
            result[i] = wordMovedBack(first + i, dayShift);
        }
        return trimmed(first, result);
    }

    /** Every day dayShift days later; {@link #EVERY_DAY} stays as it is. */
    ServiceDays movedLater(int dayShift) {
        return movedBack(-dayShift);
    }

    /** The days of this service on which {@code other} does not run; {@link #EVERY_DAY} loses only every day. */
    ServiceDays minus(ServiceDays other) {
        if (other == EVERY_DAY) return new ServiceDays(0, new long[0]);
        if (this == EVERY_DAY) return this;
        long[] result = words.clone();
        for (int i = 0; i < result.length; i++) result[i] &= ~other.wordAt(firstWord + i);
        return trimmed(firstWord, result);
    }

    private static ServiceDays trimmed(int firstWord, long[] words) {
        int start = 0;
        int end = words.length;
        while (start < end && words[start] == 0) start++;
        while (end > start && words[end - 1] == 0) end--;
        // Every caller passes an array of its own
        if (start == 0 && end == words.length) return new ServiceDays(firstWord, words);
        return new ServiceDays(firstWord + start, Arrays.copyOfRange(words, start, end));
    }

    /** Word {@code word} as if every day ran dayShift days earlier: bit j is day {@code word * 64 + j + dayShift}. */
    private long wordMovedBack(int word, int dayShift) {
        int from = word + Math.floorDiv(dayShift, DAYS_PER_WORD);
        int bits = Math.floorMod(dayShift, DAYS_PER_WORD);
        long low = wordAt(from) >>> bits;
        return bits == 0 ? low : low | wordAt(from + 1) << (DAYS_PER_WORD - bits);
    }

    private long wordAt(int word) {
        int i = word - firstWord;
        return i >= 0 && i < words.length ? words[i] : 0;
    }
}
