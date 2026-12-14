package com.railradius.service;

import java.util.Locale;

/**
 * Which trips a search rides (#241, #280). Live keeps the promise "what you see is what you can book": only current
 * sources. Theoretical also rides the trips of expired feeds on their rolling calendar ({@link RollingCalendar}), to
 * show where the network reaches in principle. A trip's store byte says which it is
 * ({@link DataQuality#isTheoretical}). Network reach (#281) uses every trip's stops and ignores times and days: it is
 * searched by {@link NetworkReachSearch}, not by the timed search.
 */
public enum NetworkMode {
    LIVE,
    THEORETICAL,
    NETWORK;

    /**
     * The mode a request names as {@code live}, {@code theoretical} or {@code network}; {@link #LIVE} when it names
     * none.
     *
     * @throws SearchRefusal if it names another
     */
    public static NetworkMode parse(String name) {
        if (name == null) return LIVE;
        return switch (name) {
            case "live" -> LIVE;
            case "theoretical" -> THEORETICAL;
            case "network" -> NETWORK;
            default -> throw SearchRefusal.invalid("The mode must be live, theoretical or network");
        };
    }

    /** As a request names it. */
    String paramValue() {
        return name().toLowerCase(Locale.ROOT);
    }

    /** Whether a search in this mode rides the trip with this store byte. */
    boolean rides(byte qualityBits) {
        return this != LIVE || !DataQuality.isTheoretical(qualityBits);
    }

    /** Whether its results have journey times and days: all but {@link #NETWORK}'s. */
    public boolean hasTimes() {
        return this != NETWORK;
    }
}
