package com.railradius.service;

import com.railradius.util.Step;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;

/**
 * Keeps out what the search engine can't take as a whole. It searches one timetable of all trains, so a store beyond
 * its limits would stop every search with times; a single trip beyond them is left out before ({@link TripLimits}).
 */
@Component
@Slf4j
class EngineLimits {

    // Each check holds a timetable outside the heap; a server with two processors has little memory too
    private static final int MIN_PROCESSORS_SIDE_BY_SIDE = 4;

    private final NativeEngine engine;

    @Autowired
    EngineLimits(@Value("${railradius.search.engine-dir:../engine/target/release}") String engineDirectory) {
        this(NativeEngine.required(engineDirectory));
    }

    EngineLimits(NativeEngine engine) {
        this.engine = engine;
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
                    engine.timetable(store, Cities.NONE, mode, horizon, todayEpochDay).close();
                    return null;
                });
                checks.add(check);
                // The next one may start even if this one fails, which shows below
                if (!sideBySide) check.await();
            }
        }
        checks.forEach(EngineLimits::requirePassed);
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
