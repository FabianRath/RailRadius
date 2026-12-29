package com.railradius.service;

import com.railradius.util.GtfsTime;

import java.util.Optional;

/**
 * Which trips the search engine can't take. It searches one timetable of all trains, so a single trip beyond its
 * limits would stop every search with times.
 */
final class TripLimits {

    // The engine packs a ride's stop and minute into so many bits (engine/src/search/lists.rs)
    static final int MAX_STOPS = 127;
    static final int MAX_MINUTE = 8191;

    private TripLimits() {
    }

    /** Why the engine can't take the trip; empty if it can. */
    static Optional<String> problemOf(MergedTrips.Trip trip) {
        int stops = trip.stopCount();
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
}
