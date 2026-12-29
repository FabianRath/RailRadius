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
    private final EngineLimits engineLimits;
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
        List<Path> zips = feedLoader.loadDirectory(directory, network, progress, todayEpochDay);
        log.info("Parsed the feeds in {} ms", System.currentTimeMillis() - startMs);
        progress.enter(GtfsLoadProgress.Phase.MERGING);
        List<FlaggedStation> flagged = mergeStations(network, deduplicator, stationSanity, networkRegions);

        long connected = network.connectedStationCount();
        log.info("Total stations  : {} ({} connected, {} isolated)",
                network.stationCount(), connected, network.stationCount() - connected);
        log.info("Total edges     : {}", network.edgeCount());

        progress.enter(GtfsLoadProgress.Phase.SAVING);
        BinaryCacheStore.BinaryCacheData served = network.servedData(todayEpochDay);
        Step<Void> check = Step.start("store-check", () -> {
            engineLimits.check(served.store(), todayEpochDay);
            return null;
        });
        BinaryCacheStore.BinaryCacheData data =
                served.withDisplayNames(stationDisplayNames.of(network, served.stations()));
        binaryCacheStore.save(data, zips, zipsHash, check::join);
        // Only now is it known that this load's data is used, so the report of the one before stays until then
        stationSanity.publish(network, flagged);
        return data;
    }

    /**
     * Countries, sanity flags, station merge and regions of the loaded feeds, in the order they depend on. Returns the
     * flags, to publish once the load's data is used.
     */
    static List<FlaggedStation> mergeStations(RailNetwork network, StationDeduplicator deduplicator,
                              StationSanity stationSanity,
                              NetworkRegions networkRegions) {
        deduplicator.assignCountries(network);
        // Before the merge, so each flagged stop is reported as its feed has it
        List<FlaggedStation> flagged = stationSanity.flag(network);
        deduplicator.deduplicate(network);
        networkRegions.assign(network);
        return flagged;
    }
}
