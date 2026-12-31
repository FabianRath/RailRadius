package com.railradius.service;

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
 * The data refresh's packed timetables (#486): for each region of the built store its packed file and the updates from
 * the versions that were served, in one zip beside the store ({@link PackedBundle}). Those versions are taken from the
 * served store at each run and kept in the refresh's own folder, so a store that is held or never deployed pushes none
 * out, and one deployed from another computer counts too.
 * <p>
 * The versions are those the app computes: both load the store file the same way and write the same quick file.
 */
@Slf4j
@RequiredArgsConstructor
class RefreshPacking {

    private static final String VERSIONS = "served-versions";

    private final NativeEngine engine;
    // The refresh's folder
    private final Path directory;

    /** A region of a store, its version and its unpacked file. */
    private interface RegionFile {
        void take(String region, String version, Path unpacked) throws IOException;
    }

    void pack(Path servedStore, Path builtStore, LocalDate today) throws IOException {
        Path work = Files.createTempDirectory(builtStore.toAbsolutePath().getParent(), "packing-");
        try {
            PackedTimetables timetables = new PackedTimetables(engine, directory.resolve(VERSIONS), work);
            keepServed(servedStore, today, work, timetables);
            List<PackedBundle.Region> regions = new ArrayList<>();
            forEachRegion(builtStore, today, work, (region, version, unpacked) -> regions.add(
                    new PackedBundle.Region(region, version,
                            timetables.make(region, version, unpacked, (int) today.toEpochDay()))));
            PackedBundle.write(builtStore.resolveSibling(PackedBundle.FILE_NAME), regions);
            log.info("Packed timetables of {} regions, {} updates", regions.size(),
                    regions.stream().mapToInt(region -> region.made().updates().size()).sum());
        } finally {
            FileSystemUtils.deleteRecursively(work);
        }
    }

    /** Without them there is nothing to update from, which costs browsers a download, not the release. */
    private void keepServed(Path servedStore, LocalDate today, Path work, PackedTimetables timetables) {
        if (!Files.exists(servedStore)) return;
        try {
            forEachRegion(servedStore, today, work, timetables::store);
        } catch (IOException | RuntimeException e) {
            log.warn("The served store's timetables are not kept: no updates from them", e);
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
            taker.take(region.name(), BrowserDataStore.writeQuick(engine, unpacked, work).version(), unpacked);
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
