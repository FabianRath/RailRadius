package com.railradius.service;

import com.railradius.dto.FlaggedStation;
import com.railradius.util.FeedFiles;
import com.railradius.util.Step;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.nio.file.Path;
import java.util.List;

/**
 * Builds what the app serves from the GTFS zips and writes it to the binary cache file: for the app's own load
 * ({@link GtfsDataService}) and for the data refresh, which builds in a process of its own ({@link DataRefresh}).
 */
@Service
@Slf4j
@RequiredArgsConstructor
class GtfsStoreBuilder {

    private final GtfsFeedLoader feedLoader;
    private final StationSanity stationSanity;
    private final StationDeduplicator deduplicator;
    private final NetworkRegions networkRegions;
    private final StationDisplayNames stationDisplayNames;
    private final SearchLimits searchLimits;
    private final BinaryCacheStore binaryCacheStore;

    /**
     * Fills {@code network}, which is empty, from the zips of the directory.
     *
     * @throws IllegalStateException if the search can't take the store; nothing is written then
     */
    BinaryCacheStore.BinaryCacheData build(Path directory, RailNetwork network, GtfsLoadProgress progress,
                                           int todayEpochDay) {
        ZipsHash zipsHash = ZipsHash.start(FeedFiles.zips(directory));
        long startMs = System.currentTimeMillis();
        List<Path> zips = feedLoader.loadDirectory(directory.toString(), network, progress, todayEpochDay);
        long durationMs = System.currentTimeMillis() - startMs;
        progress.enter(GtfsLoadProgress.Phase.MERGING);
        // Before the merge, so each flagged stop is reported as its feed has it
        List<FlaggedStation> flagged = stationSanity.flag(network);
        deduplicator.deduplicate(network);
        stationSanity.publish(network, flagged);
        networkRegions.assign(network);

        long connected = network.connectedStationCount();
        log.info("=== Loading complete in {}ms ===", durationMs);
        log.info("Total stations  : {} ({} connected, {} isolated)",
                network.stationCount(), connected, network.stationCount() - connected);
        log.info("Graph nodes     : {}", network.nodeCount());
        log.info("Total edges     : {}", network.edgeCount());

        progress.enter(GtfsLoadProgress.Phase.SAVING);
        BinaryCacheStore.BinaryCacheData served = network.servedData(todayEpochDay);
        Step<Void> check = Step.start("store-check", () -> {
            searchLimits.check(served.store(), todayEpochDay);
            return null;
        });
        BinaryCacheStore.BinaryCacheData data =
                served.withDisplayNames(stationDisplayNames.of(network, served.stations()));
        binaryCacheStore.save(data, zips, zipsHash, check::join);
        return data;
    }
}
