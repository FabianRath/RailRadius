package com.railradius.service;

import java.util.Locale;

/**
 * How exactly a trip's days are known (#241, #259), most exact first. It labels a trip and never hides one: the search
 * rides every tier, and journeys and the map say where days are estimated.
 * <p>
 * A store keeps it as one byte per trip ({@link #bits}): bits 0–1 hold the tier, bit 2 is set for a trip that only
 * the theoretical mode rides (#241, #280: an expired feed on its rolling calendar), so that mode needs no new file
 * format. Bits 3–4 hold which clocks show summer time while it runs ({@link ClockPhase}, #395), for the same reason.
 */
enum DataQuality {
    /** A dated GTFS feed: the days are the operator's. */
    EXACT,
    /** Converted from a timetable that is not GTFS (#245): the days are worked out, not published per date. */
    CONVERTED,
    /** Entered by hand (#246). */
    MANUAL;

    private static final int TIER_BITS = 0b11;
    private static final int THEORETICAL_BIT = 0b100;
    private static final int CLOCK_SHIFT = 3;
    private static final DataQuality[] TIERS = values();

    /** The tier of a store's byte. */
    static DataQuality ofBits(byte bits) {
        return TIERS[bits & TIER_BITS];
    }

    /** The tier named in a feed's {@code railradius_quality} column or {@code feed-quality.txt}, case ignored. */
    static DataQuality parse(String name) {
        return valueOf(name.strip().toUpperCase(Locale.ROOT));
    }

    /** The more exact of the two: the same train in two sources has the better source's days. */
    static DataQuality moreExact(DataQuality a, DataQuality b) {
        return a.ordinal() <= b.ordinal() ? a : b;
    }

    /** The less exact of the two: a train joined from both is known no better than its worse part. */
    static DataQuality lessExact(DataQuality a, DataQuality b) {
        return moreExact(a, b) == a ? b : a;
    }

    /** A store's byte: the tier, with {@link #isTheoretical} set if theoretical, and the phase. */
    byte bits(boolean theoretical, ClockPhase phase) {
        return (byte) (ordinal() | (theoretical ? THEORETICAL_BIT : 0) | phase.ordinal() << CLOCK_SHIFT);
    }

    /** The store's byte with this tier instead of its own. */
    byte in(byte bits) {
        return (byte) (group(bits) | ordinal());
    }

    /**
     * What of a store's byte keeps two trips apart that have the same stations and times: whether they are theoretical,
     * and the phase of the clocks.
     */
    static int group(byte bits) {
        return bits & ~TIER_BITS;
    }

    /** The {@link ClockPhase} in a store's byte, for comparing it with another's. */
    static int phaseBits(byte bits) {
        return bits >> CLOCK_SHIFT;
    }

    /** Whether a store's byte marks a trip that only the theoretical mode rides ({@link NetworkMode}). */
    static boolean isTheoretical(byte bits) {
        return (bits & THEORETICAL_BIT) != 0;
    }

    /** Whether the days are estimated rather than published per date. */
    boolean isEstimated() {
        return this != EXACT;
    }
}
