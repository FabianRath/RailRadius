package com.railradius.service;

/**
 * How often a station can be reached the way its path shows (#421), as the engine counts it
 * ({@code engine/src/search/frequency.rs}): on how many of the covered days there is a journey with as many changes at
 * most a quarter slower than the fastest, or 30 min if that is more, and how many departures from the start those days
 * have together. The covered days are the 4 weeks from today, or those until a timetable of the path ends before.
 */
record Frequency(int days, int departures, int coveredDays) {

    /** Not counted: the whole timetable's searches compare days by weekday only, the network reach has none. */
    static final Frequency NONE = new Frequency(0, 0, 0);

    /** From one number of the engine's result: the days in the lowest byte, the covered ones in the next. */
    static Frequency ofPacked(int packed) {
        return new Frequency(packed & 0xFF, packed >>> 2 * Byte.SIZE, packed >>> Byte.SIZE & 0xFF);
    }

    boolean isCounted() {
        return coveredDays > 0;
    }

    /** Whether a timetable ends within the 4 weeks and only its days are counted. */
    boolean endsEarly() {
        return isCounted() && coveredDays < SearchHorizon.FOUR_WEEKS_DAYS;
    }
}
