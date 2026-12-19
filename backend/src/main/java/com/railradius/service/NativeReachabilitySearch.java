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
 * The search with times on the Rust engine (#273, {@link NativeEngine}): it finds exactly what
 * {@link CompactReachabilitySearch} finds, which stays the oracle it is checked against until it is removed. The
 * engine searches a copy of the served store, made at the first search on it. Without the engine's library, which
 * {@code scripts/engine.sh build} makes, the server searches with the Java search instead.
 */
@Component
@Slf4j
public class NativeReachabilitySearch implements TimedSearch {

    private final TransitGraph graph;
    private final NativeEngine engine;
    // The copy of the store searched last; a load replaces it
    private TimetableStore copiedFrom;
    private NativeEngine.Store copy;

    @Autowired
    public NativeReachabilitySearch(
            TransitGraph graph, @Value("${railradius.search.engine-dir:../engine/target/release}") String engineDir) {
        this(graph, NativeEngine.load(Path.of(engineDir)).orElse(null));
        if (engine == null) log.warn("No search engine library in {}: searching with the Java search", engineDir);
    }

    NativeReachabilitySearch(TransitGraph graph, NativeEngine engine) {
        this.graph = graph;
        this.engine = engine;
    }

    /** False without the engine's library. */
    boolean isLoaded() {
        return engine != null;
    }

    /**
     * Per station its paths by ascending transfers, as {@link CompactReachabilitySearch#search} finds them.
     *
     * @throws SearchRefusal if the search runs past its deadline; it returns nothing then
     */
    @Override
    public CompactResult search(String startId, int maxTransfers, int minTransferMins, int maxTransferMins,
                                NetworkMode mode, SearchHorizon horizon, Duration deadline,
                                Consumer<Map<String, CompactResult.PathSummary>> roundPaths) {
        if (!mode.hasTimes()) throw new IllegalArgumentException("No timed search in the mode " + mode);
        long startNanos = System.nanoTime();
        ServedGraph served = graph.served();
        TimetableStore store = served.store();
        int startIndex = store.stations().indexOf(startId).orElse(NativeEngine.NO_START);
        try (NativeEngine.Search search = start(store, startIndex, maxTransfers, minTransferMins, maxTransferMins,
                mode, horizon, deadline)) {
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
            CompactResult result = new CompactResult(served, graph, horizon, startId, found.labels(), found.chosen(),
                    found.maxTransfers());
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
                                                   SearchHorizon horizon, Duration deadline) {
        if (store != copiedFrom) {
            long startNanos = System.nanoTime();
            NativeEngine.Store replaced = copy;
            copy = engine.store(store);
            copiedFrom = store;
            if (replaced != null) replaced.close();
            log.info("Copied the timetable store to the search engine in {} ms", millisSince(startNanos));
        }
        return engine.start(copy, startIndex, maxTransfers, minTransferMins, maxTransferMins, mode, horizon,
                graph.todayEpochDay(), deadline);
    }

    /** The round's paths by station ID. */
    private static Map<String, CompactResult.PathSummary> paths(TimetableStore store, int[] values) {
        Map<String, CompactResult.PathSummary> paths = new HashMap<>();
        for (int i = 0; i < values.length; i += NativeEngine.VALUES_PER_ROUND_PATH) {
            paths.put(store.stations().id(values[i]),
                    new CompactResult.PathSummary(values[i + 1], values[i + 2], values[i + 3] != 0));
        }
        return paths;
    }

    private static long millisSince(long startNanos) {
        return TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos);
    }
}
