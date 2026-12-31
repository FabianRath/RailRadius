package com.railradius.service;

import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.scheduling.annotation.Async;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

/**
 * The search with times (#273): the Rust engine ({@link NativeEngine}, {@code engine/}) searches a timetable it builds
 * from the served store, one per mode and horizon, at the first search that needs it and again each day; the default
 * one once the server is up. The server does not start without the engine's library, which
 * {@code scripts/engine.sh build} makes.
 */
@Component
@Slf4j
public class NativeReachabilitySearch {

    /** A search that may run as long as it takes. */
    public static final Duration NO_DEADLINE = Duration.ofNanos(Long.MAX_VALUE);

    private final TransitGraph graph;
    private final NativeEngine engine;
    // The searches run at once, whose scratches the engine keeps
    private final int permits;
    // The timetables of the graph searched last, as of its day; a load or a new day replaces them
    private final Map<TimetableKey, NativeEngine.Timetable> timetables = new HashMap<>();
    private ServedGraph builtFrom;
    private int builtForEpochDay;

    private record TimetableKey(NetworkMode mode, SearchHorizon horizon) {}

    /** @throws IllegalStateException without the engine's library in the folder */
    @Autowired
    public NativeReachabilitySearch(
            TransitGraph graph, @Value("${railradius.search.engine-dir:../engine/target/release}") String engineDir,
            @Value("${railradius.search.gate.permits:2}") int permits) {
        this(graph, NativeEngine.required(engineDir), permits);
    }

    NativeReachabilitySearch(TransitGraph graph, NativeEngine engine, int permits) {
        this.graph = graph;
        this.engine = engine;
        this.permits = permits;
    }

    /** Builds the default search's timetable once the server is up, so the first visitor does not wait for it. */
    @Async
    @EventListener(ApplicationReadyEvent.class)
    public synchronized void prepareDefaultTimetable() {
        if (!graph.isDataLoaded()) return;
        timetable(graph.served(), new TimetableKey(NetworkMode.LIVE, SearchHorizon.FOUR_WEEKS),
                graph.todayEpochDay());
    }

    /**
     * Per station the path with the fewest transfers among the journeys within the options' limit; the start has an
     * empty path. From a city (#423) journeys begin at any of its stations, and none ends at one. After each round,
     * roundPaths gets the paths that round found, by station (never the start or a city's stations).
     *
     * @throws SearchRefusal if the search runs past its deadline; it returns nothing then
     * @throws IllegalArgumentException for a mode without times: {@link NetworkReachSearch} searches that
     */
    public CompactResult search(SearchOptions options, Duration deadline,
                                Consumer<Map<String, CompactResult.PathSummary>> roundPaths) {
        if (!options.mode().hasTimes()) {
            throw new IllegalArgumentException("No timed search in the mode " + options.mode());
        }
        long startNanos = System.nanoTime();
        int todayEpochDay = graph.todayEpochDay();
        ServedGraph served = graph.served();
        TimetableStore store = served.store();
        try (NativeEngine.Search search = start(served, options, todayEpochDay, deadline)) {
            for (int round = 0; ; round++) {
                int added = search.nextRound();
                if (added == NativeEngine.NO_ROUND) break;
                if (added == NativeEngine.STOPPED) {
                    log.warn("  Search {} stopped in round {} after {} ms, over its {} ms deadline", options.label(),
                            round, millisSince(startNanos), deadline.toMillis());
                    throw SearchRefusal.tooSlow();
                }
                if (added > 0) roundPaths.accept(paths(store, search.roundPaths(added)));
            }
            NativeEngine.Result found = search.result();
            CompactResult result = new CompactResult(served, graph, todayEpochDay, options.horizon(),
                    options.mode(), options.startId(), found.labels(), found.labelOfStation(),
                    found.frequencyOfStation(), options.maxTransfers());
            log.info("  Search stats (native): {} stations; {} ms, result {}", result.stationCount(),
                    millisSince(startNanos), String.format("%.2f MB", result.sizeBytes() / 1e6));
            return result;
        }
    }

    /** Starts the search on its timetable, while no other call replaces that. */
    private synchronized NativeEngine.Search start(ServedGraph served, SearchOptions options, int todayEpochDay,
                                                   Duration deadline) {
        NativeEngine.Timetable timetable =
                timetable(served, new TimetableKey(options.mode(), options.horizon()), todayEpochDay);
        int startIndex = served.cities().startIndex(options.startId(), served.store().stations())
                .orElse(NativeEngine.NO_START);
        return engine.start(timetable, startIndex, options, deadline, permits);
    }

    /**
     * The graph's timetable for the day, built first if there is none yet. Those of another graph or day are let go of;
     * the searches running on them keep them until they end.
     */
    private NativeEngine.Timetable timetable(ServedGraph served, TimetableKey wanted, int todayEpochDay) {
        if (served != builtFrom || todayEpochDay != builtForEpochDay) {
            freeTimetables();
            builtFrom = served;
            builtForEpochDay = todayEpochDay;
        }
        return timetables.computeIfAbsent(wanted, key -> {
            long startNanos = System.nanoTime();
            NativeEngine.Timetable built = engine.timetable(served.store(), served.cities(), key.mode(), key.horizon(),
                    todayEpochDay);
            log.info("Built the {} {} timetable in {} ms", key.mode(), key.horizon(), millisSince(startNanos));
            return built;
        });
    }

    /**
     * Lets go of the timetables' native memory and of the graph they were built from; the next search builds its
     * timetable again. Public so that a call goes through {@code @Async}'s proxy to the bean.
     */
    public synchronized void freeTimetables() {
        timetables.values().forEach(NativeEngine.Timetable::close);
        timetables.clear();
        builtFrom = null;
    }

    /** The round's paths by station ID. */
    private static Map<String, CompactResult.PathSummary> paths(TimetableStore store, int[] values) {
        Map<String, CompactResult.PathSummary> paths = new HashMap<>();
        for (int i = 0; i < values.length; i += NativeEngine.VALUES_PER_ROUND_PATH) {
            paths.put(store.stations().id(values[i]),
                    new CompactResult.PathSummary(values[i + 1], values[i + 2], values[i + 3] != 0, false,
                            new Frequency(values[i + 4], values[i + 5], values[i + 6])));
        }
        return paths;
    }

    private static long millisSince(long startNanos) {
        return TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos);
    }
}
