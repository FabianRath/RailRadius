package com.railradius.service;

/**
 * The days a search boards each trip on, as {@link WeekPeriodDays}: those of its day pattern, by pattern index in
 * patternDays, and none for a trip its mode doesn't ride (#280), so that trip is never boarded.
 */
record TripDays(TimetableStore store, long[] patternDays, NetworkMode mode) {

    long of(int trip) {
        return store.ridesIn(mode, trip) ? patternDays[store.dayPattern(trip)] : 0;
    }
}
