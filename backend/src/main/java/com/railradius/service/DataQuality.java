package com.railradius.service;

import java.util.Locale;

/**
 * How exactly a trip's days are known (#241, #259), most exact first. It labels a trip and never hides one: the search
 * rides every tier, and journeys and the map say where days are estimated.
 * <p>
 * A store keeps it as one byte per trip ({@link #bits}): bits 0–1 hold the tier. Bit 2 is kept free for the trips that
 * are only theoretical (#241: an expired source, or a hand-entered file past its review date), so that mode needs no
 * new file format.
 */
enum DataQuality {
    /** A dated GTFS feed: the days are the operator's. */
    EXACT,
    /** Converted from a timetable that is not GTFS (#245): the days are worked out, not published per date. */
    CONVERTED,
    /** Entered by hand (#246). */
    MANUAL;

    private static final int TIER_BITS = 0b11;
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

    byte bits() {
        return (byte) ordinal();
    }

    /** Whether the days are estimated rather than published per date. */
    boolean isEstimated() {
        return this != EXACT;
    }
}
