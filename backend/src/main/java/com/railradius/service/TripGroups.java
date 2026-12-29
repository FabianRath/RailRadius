package com.railradius.service;

import java.util.Arrays;
import java.util.function.IntFunction;
import java.util.function.IntUnaryOperator;
import java.util.stream.IntStream;

/**
 * The trips of a list grouped by what makes two of them alike ({@link TripColumns#isAlike}): the groups in the order
 * of their first trip, and the trips of a group in the order of the list. Trips are named by their place in the list.
 */
final class TripGroups {

    private static final int NONE = -1;
    // At most half full, so probe runs stay short
    private static final int SLOTS_PER_TRIP = 2;

    interface Alikeness {
        boolean isAlike(int trip, int other);
    }

    private int groupCount;
    private final int[] firstOfGroup;
    // By trip the next one of its group
    private final int[] next;

    /** hashes: by trip, the same for trips alike. */
    TripGroups(int[] hashes, Alikeness alikeness) {
        int tripCount = hashes.length;
        int[] groupBySlot = new int[Integer.highestOneBit(Math.max(1, tripCount * SLOTS_PER_TRIP)) << 1];
        int[] first = new int[tripCount];
        int[] last = new int[tripCount];
        next = new int[tripCount];
        Arrays.fill(next, NONE);
        for (int trip = 0; trip < tripCount; trip++) {
            int slot = LongHash.of(hashes[trip]) & (groupBySlot.length - 1);
            while (groupBySlot[slot] != 0) {
                int known = first[groupBySlot[slot] - 1];
                if (hashes[known] == hashes[trip] && alikeness.isAlike(known, trip)) break;
                slot = (slot + 1) & (groupBySlot.length - 1);
            }
            if (groupBySlot[slot] == 0) {
                first[groupCount] = trip;
                last[groupCount] = trip;
                groupBySlot[slot] = ++groupCount;
            } else {
                int group = groupBySlot[slot] - 1;
                next[last[group]] = trip;
                last[group] = trip;
            }
        }
        firstOfGroup = Arrays.copyOf(first, groupCount);
    }

    /** Groups the trips at places 0 to size - 1, each the trip at index.applyAsInt(place) of columns.apply(place). */
    static TripGroups ofAlike(int size, IntFunction<TripColumns> columns, IntUnaryOperator index) {
        int[] hashes = new int[size];
        Arrays.parallelSetAll(hashes, place -> columns.apply(place).alikeHash(index.applyAsInt(place)));
        return new TripGroups(hashes, (place, other) -> columns.apply(place)
                .isAlike(index.applyAsInt(place), columns.apply(other), index.applyAsInt(other)));
    }

    int size() {
        return groupCount;
    }

    int firstTrip(int group) {
        return firstOfGroup[group];
    }

    boolean hasOneTrip(int group) {
        return next[firstOfGroup[group]] == NONE;
    }

    IntStream trips(int group) {
        return IntStream.iterate(firstOfGroup[group], trip -> trip != NONE, trip -> next[trip]);
    }
}
