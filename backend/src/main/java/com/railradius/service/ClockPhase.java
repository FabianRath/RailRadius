package com.railradius.service;

/**
 * Whether a feed's clock and the reference clock ({@link FeedClock}) show summer time together. While only one of them
 * does, a train's times on the reference clock are an hour off those it has for most of the year, and are those of the
 * train an hour before or after it. Trips of two phases are never the same train, however alike their times (#395).
 */
enum ClockPhase {
    /** Both show summer time, or neither: all year for a feed of the EU rules. */
    TOGETHER,
    /** The reference clock is an hour ahead of where it is most of the time: summer in Japan. */
    REFERENCE_AHEAD,
    /** The feed's clock is: the last two weeks of March in North America. */
    FEED_AHEAD;

    /** By how many seconds the feed's times are moved, less by how many they would be if neither showed summer time. */
    static ClockPhase of(int secondsMovedMore) {
        if (secondsMovedMore == 0) return TOGETHER;
        return secondsMovedMore > 0 ? REFERENCE_AHEAD : FEED_AHEAD;
    }
}
