package com.railradius.service;

import com.railradius.dto.GtfsLoadStatus;
import com.railradius.util.FeedFiles;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import jakarta.annotation.PostConstruct;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;

/** Serves a graph at startup (from the binary cache file, else from the zips) and on reload. */
@Service
@Slf4j
@RequiredArgsConstructor
public class GtfsDataService {

    private final TransitGraph graph;
    private final GtfsStoreBuilder storeBuilder;
    private final BinaryCacheStore binaryCacheStore;
    private final ReachabilityCache reachabilityCache;
    private final NativeReachabilitySearch search;
    private final GtfsLoadProgress loadProgress;
    private final ServedSummaries servedSummaries;
    private final BrowserDataStore browserDataStore;
    private final LandscapeStore landscapeStore;
    private final MapNamesStore mapNamesStore;
    private final TrackLines trackLines;
    private final UntimedLines untimedLines;
    private final GtfsDirectory gtfsDirectory;

    @Value("${railradius.gtfs.auto-load-from-files:false}")
    private boolean autoLoadFromFiles;

    // The network a load from the zips is building, for its progress; null when none runs
    private volatile RailNetwork loadingNetwork;
    // Each load builds a whole graph, so two at once would double the peak memory and mix their progress (#20)
    private final AtomicBoolean loading = new AtomicBoolean();
    // A load leaves gigabytes of garbage, and G1 on its own keeps that heap for minutes after it. A field, as the tests
    // load hundreds of tiny feeds and a full collection takes longer than such a load
    private Runnable collectGarbage = System::gc;

    @PostConstruct
    public void initialize() {
        log.info("=== RailRadius GTFS Data Loader ===");
        Optional<BinaryCacheStore.BinaryCacheData> cached = binaryCacheStore.load();
        if (cached.isPresent()) {
            serve(cached.get());
            log.info("GTFS data loaded from the binary cache: {} stations, {} graph nodes, {} edges",
                    graph.stationCount(), graph.nodeCount(), graph.edgeCount());
            return;
        }
        if (!autoLoadFromFiles) {
            log.info("GTFS auto-load disabled. Use POST /api/admin/reload-gtfs to load from files.");
            return;
        }
        if (FeedFiles.zips(gtfsDirectory.path()).isEmpty()) {
            log.warn("No GTFS zips in {}. Download the feeds in the admin panel (Feeds tab), then reload GTFS.",
                    gtfsDirectory.path());
            return;
        }
        loadFromFiles();
    }

    /**
     * Loads the zips and serves what they hold; throws {@link GtfsLoadRunning} while another load or a feed download
     * runs.
     */
    public void loadFromFiles() {
        if (!loading.compareAndSet(false, true)) throw new GtfsLoadRunning();
        try {
            if (!gtfsDirectory.zipsInUse().tryLock()) throw new GtfsLoadRunning("A feed download is running");
            try {
                loadFromFilesAlone();
            } finally {
                gtfsDirectory.zipsInUse().unlock();
            }
        } finally {
            loading.set(false);
        }
    }

    private void loadFromFilesAlone() {
        log.info("=== Loading GTFS from files ===");
        log.info("Scanning directory: {}", gtfsDirectory.path());
        // The graph from before is served until the new one is built, and stays if the load fails (#17)
        loadProgress.start();
        boolean served = false;
        try {
            loadingNetwork = new RailNetwork();
            serve(storeBuilder.build(gtfsDirectory.path(), loadingNetwork, loadProgress, graph.todayEpochDay()));
            served = true;
        } finally {
            // Also after an Error, such as out of memory: else the load stays running for the admin panel
            if (!served) loadProgress.enter(GtfsLoadProgress.Phase.FAILED);
            loadingNetwork = null;
            collectGarbage.run();
        }
        loadProgress.enter(GtfsLoadProgress.Phase.DONE);
    }

    /**
     * Makes the data the served graph, joined with the lines without timetable (#297), drops the stored results and
     * the search's timetables, which are of the one from before, and starts building its summaries, then its
     * names by area, its browser data and its landscape. Warns if the track network doesn't fit the stations.
     */
    private void serve(BinaryCacheStore.BinaryCacheData data) {
        graph.serve(data, untimedLines.joinedTo(data.stations(), data.store()));
        trackLines.checkCoverage(data.stations());
        reachabilityCache.clear();
        // Else their timetables and the replaced store stay until the next search
        search.freeTimetables();
        // One after the other, so their memory does not add up; the summaries first, as a page's first view waits
        // for the coverage among them, while it can search without the browser data
        servedSummaries.prepare().whenComplete((done, failure) -> {
            if (failure != null) log.error("Failed to build the served summaries", failure);
            mapNamesStore.buildServed()
                    .thenCompose(named -> browserDataStore.buildServed())
                    .whenComplete((built, error) -> {
                        if (error != null) log.error("Failed to build the names or the browser data", error);
                        landscapeStore.buildServed();
                    });
        });
    }

    public void clearCache() {
        binaryCacheStore.delete();
    }

    public Map<String, Object> getCacheStats() {
        return Map.of(
            "cacheFile", binaryCacheStore.path(),
            "cacheExists", binaryCacheStore.exists(),
            "cacheSizeMB", binaryCacheStore.sizeMb(),
            "dataLoaded", graph.isDataLoaded(),
            "stationCount", graph.stationCount(),
            "graphNodeCount", graph.nodeCount(),
            "connectionCount", graph.edgeCount()
        );
    }

    public GtfsLoadStatus getLoadStatus() {
        RailNetwork network = loadingNetwork;
        return network != null ? loadProgress.status(network.stationCount(), network.edgeCount())
                : loadProgress.status(graph.stationCount(), graph.edgeCount());
    }
}
