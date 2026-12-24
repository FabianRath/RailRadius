package com.railradius.service;

import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.nio.file.Path;
import java.time.Duration;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

/**
 * The search with times (#273): the Rust engine ({@link NativeEngine}, {@code engine/}) searches a copy of the served
 * store, made at the first search on it. The server does not start without the engine's library, which
 * {@code scripts/engine.sh build} makes.
 */
@Component
@Slf4j
public class NativeReachabilitySearch {

    /** A search that may run as long as it takes. */
    public static final Duration NO_DEADLINE = Duration.ofNanos(Long.MAX_VALUE);

    private final TransitGraph graph;
    private final NativeEngine engine;
    // The copy of the store searched last; a load replaces it
    private TimetableStore copiedFrom;
    private NativeEngine.Store copy;

    /** @throws IllegalStateException without the engine's library in the folder */
    @Autowired
    public NativeReachabilitySearch(
            TransitGraph graph, @Value("${railradius.search.engine-dir:../engine/target/release}") String engineDir) {
        this(graph, NativeEngine.load(Path.of(engineDir)).orElseThrow(() -> new IllegalStateException(
                "No search engine library in " + Path.of(engineDir).toAbsolutePath()
                        + ": build it with scripts/engine.sh build, or set railradius.search.engine-dir")));
    }

    NativeReachabilitySearch(TransitGraph graph, NativeEngine engine) {
        this.graph = graph;
        this.engine = engine;
    }

    /**
     * Per station the fastest path for each transfer count that is faster than every path with fewer transfers,
     * ordered by ascending transfers; the start station has an empty path. After each round, roundPaths gets the path
     * that round added to each station it added one to (never the start station).
     *
     * @throws SearchRefusal if the search runs past its deadline; it returns nothing then
     * @throws IllegalArgumentException for a mode without times: {@link NetworkReachSearch} searches that
     */
    public CompactResult search(String startId, int maxTransfers, int minTransferMins, int maxTransferMins,
                                NetworkMode mode, SearchHorizon horizon, Duration deadline,
                                Consumer<Map<String, CompactResult.PathSummary>> roundPaths) {
        if (!mode.hasTimes()) throw new IllegalArgumentException("No timed search in the mode " + mode);
        long startNanos = System.nanoTime();
        int todayEpochDay = graph.todayEpochDay();
        ServedGraph served = graph.served();
        TimetableStore store = served.store();
        int startIndex = store.stations().indexOf(startId).orElse(NativeEngine.NO_START);
        try (NativeEngine.Search search = start(store, startIndex, maxTransfers, minTransferMins, maxTransferMins,
                mode, horizon, todayEpochDay, deadline)) {
            for (int round = 0; ; round++) {
                int added = search.nextRound();
                if (added == NativeEngine.NO_ROUND) break;
                if (added == NativeEngine.STOPPED) {
                    log.warn("  Search {} x{} (waits {}-{} min) stopped in round {} after {} ms, over its {} ms "
                                    + "deadline", startId, maxTransfers, minTransferMins, maxTransferMins, round,
                            millisSince(startNanos), deadline.toMillis());
                    throw SearchRefusal.tooSlow();
                }
                if (added > 0) roundPaths.accept(paths(store, search.roundPaths(added)));
            }
            NativeEngine.Result found = search.result();
            CompactResult result = new CompactResult(served, graph, todayEpochDay, horizon, startId, found.labels(),
                    found.chosen(), found.maxTransfers());
            log.info("  Search stats (native): {} stations; {} ms, result {}", result.stationCount(),
                    millisSince(startNanos), String.format("%.2f MB", result.sizeBytes() / 1e6));
            return result;
        }
    }

    /**
     * Starts the search on the copy of the store, copying it first if it is not the one copied last. The copy
     * replaced is let go of while no other search starts, and the searches running on it keep it until they end.
     */
    private synchronized NativeEngine.Search start(TimetableStore store, int startIndex, int maxTransfers,
                                                   int minTransferMins, int maxTransferMins, NetworkMode mode,
                                                   SearchHorizon horizon, int todayEpochDay, Duration deadline) {
        if (store != copiedFrom) {
            long startNanos = System.nanoTime();
            NativeEngine.Store replaced = copy;
            copy = engine.store(store);
            copiedFrom = store;
            if (replaced != null) replaced.close();
            log.info("Copied the timetable store to the search engine in {} ms", millisSince(startNanos));
        }
        return engine.start(copy, startIndex, maxTransfers, minTransferMins, maxTransferMins, mode, horizon,
                todayEpochDay, deadline);
    }

    /** The round's paths by station ID. */
    private static Map<String, CompactResult.PathSummary> paths(TimetableStore store, int[] values) {
        Map<String, CompactResult.PathSummary> paths = new HashMap<>();
        for (int i = 0; i < values.length; i += NativeEngine.VALUES_PER_ROUND_PATH) {
            paths.put(store.stations().id(values[i]),
                    new CompactResult.PathSummary(values[i + 1], values[i + 2], values[i + 3] != 0, false));
        }
        return paths;
    }

    private static long millisSince(long startNanos) {
        return TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos);
    }
}
