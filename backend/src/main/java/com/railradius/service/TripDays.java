package com.railradius.service;

/**
 * The days a search boards each trip on, as masks of its horizon ({@link SearchHorizon#mask}): those of its day
 * pattern, by pattern index in patternDays, and none for a trip its mode doesn't ride (#280), so that trip is never
 * boarded. The horizon also moves the masks past midnight.
 */
record TripDays(TimetableStore store, long[] patternDays, NetworkMode mode, SearchHorizon horizon) {

    long of(int trip) {
        return store.ridesIn(mode, trip) ? patternDays[store.dayPattern(trip)] : 0;
    }
}
