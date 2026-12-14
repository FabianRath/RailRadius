package com.railradius.service;

import java.util.Locale;

/**
 * Which trips a search rides (#241, #280). Live keeps the promise "what you see is what you can book": only current
 * sources. Theoretical also rides the trips of expired feeds on their rolling calendar ({@link RollingCalendar}), to
 * show where the network reaches in principle. A trip's store byte says which it is
 * ({@link DataQuality#isTheoretical}).
 */
public enum NetworkMode {
    LIVE,
    THEORETICAL;

    /**
     * The mode a request names as {@code live} or {@code theoretical}; {@link #LIVE} when it names none.
     *
     * @throws SearchRefusal if it names another
     */
    public static NetworkMode parse(String name) {
        if (name == null) return LIVE;
        return switch (name) {
            case "live" -> LIVE;
            case "theoretical" -> THEORETICAL;
            default -> throw SearchRefusal.invalid("The mode must be live or theoretical");
        };
    }

    /** As a request names it. */
    String paramValue() {
        return name().toLowerCase(Locale.ROOT);
    }

    /** Whether a search in this mode rides the trip with this store byte. */
    boolean rides(byte qualityBits) {
        return this == THEORETICAL || !DataQuality.isTheoretical(qualityBits);
    }
}
