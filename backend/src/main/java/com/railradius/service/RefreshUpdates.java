package com.railradius.service;

import com.railradius.service.VersionedGzipFiles.VersionedFile;
import com.railradius.util.GtfsTime;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.util.FileSystemUtils;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.InstantSource;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * The data refresh's updates (#486): for each region of the built store the updates from the versions that were served,
 * in one zip beside the store ({@link UpdateBundle}). Those versions are taken from the
 * served store at each run and kept in the refresh's own folder, so a store that is held or never deployed pushes none
 * out, and one deployed from another computer counts too.
 * <p>
 * The versions are those the app computes: both load the store file the same way and write the same quick file.
 */
@Slf4j
@RequiredArgsConstructor
class RefreshUpdates {

    private static final String VERSIONS = "served-versions";

    private final NativeEngine engine;
    // The refresh's folder
    private final Path directory;

    /** A region of a store, its quick file and its unpacked one. */
    private interface RegionFile {
        void take(String region, VersionedFile quick, Path unpacked) throws IOException;
    }

    void make(Path servedStore, Path builtStore, LocalDate today) throws IOException {
        Path work = Files.createTempDirectory(builtStore.toAbsolutePath().getParent(), "updates-");
        try {
            TimetableUpdates updates = new TimetableUpdates(engine, directory.resolve(VERSIONS), work);
            keepServed(servedStore, today, work, updates);
            List<UpdateBundle.Region> regions = new ArrayList<>();
            forEachRegion(builtStore, today, work, (region, quick, unpacked) -> regions.add(
                    new UpdateBundle.Region(region, quick.version(), updates.make(
                            region, quick.version(), quick.sizeBytes(), unpacked, (int) today.toEpochDay()))));
            UpdateBundle.write(builtStore.resolveSibling(UpdateBundle.FILE_NAME), regions);
            log.info("Updates of {} regions: {}", regions.size(),
                    regions.stream().mapToInt(region -> region.updates().size()).sum());
        } finally {
            FileSystemUtils.deleteRecursively(work);
        }
    }

    /** Without them there is nothing to update from, which costs browsers a download, not the release. */
    private void keepServed(Path servedStore, LocalDate today, Path work, TimetableUpdates updates) {
        if (!Files.exists(servedStore)) return;
        try {
            forEachRegion(servedStore, today, work,
                    (region, quick, unpacked) -> updates.store(region, quick.version(), unpacked));
        } catch (IOException | RuntimeException e) {
            log.warn("The served store's versions are not kept: no updates from them", e);
        }
    }

    /** Loads the store as the app does and lets go of it at the end, before the next one is loaded. */
    private void forEachRegion(Path storeFile, LocalDate today, Path work, RegionFile taker) throws IOException {
        ServedGraph served = load(storeFile, today);
        List<StoreRegion> regions = StoreRegion.of(served);
        Map<StoreRegion, List<FeedTimespan>> feeds = StoreRegion.feedsByRegion(served, regions);
        Path unpacked = work.resolve("unpacked.bin");
        for (StoreRegion region : regions) {
            BrowserDataFile.write(served, region, feeds.get(region), unpacked);
            taker.take(region.name(), BrowserDataStore.writeQuick(engine, unpacked, work), unpacked);
        }
    }

    private static ServedGraph load(Path storeFile, LocalDate today) throws IOException {
        // With the old IDs the app reads beside the store: the cities' stations depend on them
        TransitGraph graph = new TransitGraph(
                InstantSource.fixed(today.atStartOfDay(GtfsTime.REFERENCE_ZONE).toInstant()),
                () -> new StationNameLocalizer(StationNameData.EMPTY), () -> MovedStations.readBeside(storeFile));
        graph.serve(new BinaryCacheStore(storeFile.toString()).load()
                .orElseThrow(() -> new IllegalStateException("No usable store " + storeFile)));
        return graph.served();
    }
}
