package com.railradius.service;

import com.railradius.util.GtfsTime;
import com.railradius.util.Step;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/**
 * Keeps out of the store what the search engine can't take. It searches one timetable of all trains, so a single trip
 * beyond its limits would stop every search with times.
 */
@Component
@Slf4j
class SearchLimits {

    // The engine packs a ride's stop and minute into so many bits (engine/src/search/lists.rs)
    static final int MAX_STOPS = 127;
    static final int MAX_MINUTE = 8191;
    // Each check holds a timetable outside the heap; a server with two processors has little memory too
    private static final int MIN_PROCESSORS_SIDE_BY_SIDE = 4;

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
        long startMs = System.currentTimeMillis();
        boolean sideBySide = Runtime.getRuntime().availableProcessors() >= MIN_PROCESSORS_SIDE_BY_SIDE;
        List<Step<Void>> checks = new ArrayList<>();
        for (NetworkMode mode : NetworkMode.values()) {
            if (!mode.hasTimes()) continue;
            for (SearchHorizon horizon : SearchHorizon.values()) {
                Step<Void> check = Step.start("store-check-" + mode + "-" + horizon, () -> {
                    engine.timetable(store, mode, horizon, todayEpochDay).close();
                    return null;
                });
                checks.add(check);
                // The next one may start even if this one fails, which shows below
                if (!sideBySide) check.await();
            }
        }
        checks.forEach(SearchLimits::requirePassed);
        log.info("The search takes the new store, checked in {} ms", System.currentTimeMillis() - startMs);
    }

    private static void requirePassed(Step<Void> check) {
        try {
            check.join();
        } catch (IllegalStateException e) {
            throw new IllegalStateException(
                    "The search can't take the new store, so it is not used: " + e.getMessage(), e);
        }
    }
}
