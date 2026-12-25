package com.railradius.service;

import com.railradius.util.GtfsTime;
import java.util.Optional;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * Keeps out of the store what the search engine can't take. It searches one timetable of all trains, so a single trip
 * beyond its limits would stop every search with times.
 */
@Component
class SearchLimits {

    // The engine packs a ride's stop and minute into so many bits (engine/src/search/lists.rs)
    static final int MAX_STOPS = 127;
    static final int MAX_MINUTE = 8191;

    private final NativeEngine engine;

    @Autowired
    SearchLimits(@Value("${railradius.search.engine-dir:../engine/target/release}") String engineDirectory) {
        this(NativeEngine.required(engineDirectory));
    }

    SearchLimits(NativeEngine engine) {
        this.engine = engine;
    }

    /** Why the engine can't take the trip; empty if it can. */
    static Optional<String> problemOf(MergedTrips.Trip trip) {
        int stops = trip.stops().size();
        if (stops > MAX_STOPS) return Optional.of(stops + " stops, at most " + MAX_STOPS);
        int previous = 0;
        // The clock's minute, plus what the clock was set back on the way: feeds may restart it at midnight
        int minute = 0;
        for (int time = 0; time < 2 * stops; time++) {
            int seconds = time % 2 == 0 ? trip.arrivalSeconds(time / 2) : trip.departureSeconds(time / 2);
            if (seconds == TimetableStore.NO_LEG) continue;
            if (seconds < 0) return Optional.of("a time before its day");
            minute += Math.max(0, GtfsTime.diffMinutes(previous, seconds));
            if (minute > MAX_MINUTE) {
                return Optional.of("under way " + GtfsTime.formatDuration(minute) + " after its day began, at most "
                        + GtfsTime.formatDuration(MAX_MINUTE));
            }
            previous = seconds;
        }
        return Optional.empty();
    }

    /**
     * Has the engine take the store as every search with times would, which also counts all trips and days together.
     *
     * @throws IllegalStateException if it can't
     */
    void check(TimetableStore store, int todayEpochDay) {
        for (NetworkMode mode : NetworkMode.values()) {
            if (!mode.hasTimes()) continue;
            for (SearchHorizon horizon : SearchHorizon.values()) {
                try {
                    engine.timetable(store, mode, horizon, todayEpochDay).close();
                } catch (IllegalStateException e) {
                    throw new IllegalStateException(
                            "The search can't take the new store, so it is not used: " + e.getMessage(), e);
                }
            }
        }
    }
}
