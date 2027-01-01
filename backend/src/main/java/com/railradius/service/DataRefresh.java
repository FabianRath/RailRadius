package com.railradius.service;

import com.railradius.config.GtfsParseConfig;
import com.railradius.dto.StationSanityReport;
import com.railradius.service.FeedRegistry.FeedSource;
import com.railradius.util.FeedFiles;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Stream;

/**
 * The steps of the data refresh, each run by {@code scripts/data-refresh.sh} as a process of its own, so the memory of
 * one is gone before the next: {@code feeds} downloads what is new and keeps the old zip where {@link FeedGate}
 * refuses the new one, {@code accept <feed>} takes a refused one anyway and {@code back <feed>} the one before,
 * {@code build} builds a store from the zips, {@code check} compares it with the served one and writes the report,
 * {@code updates} makes the timetable updates that go with a released store ({@link RefreshUpdates}), {@code list} only
 * reads the feed list.
 */
@Slf4j
@RequiredArgsConstructor
class DataRefresh {

    static final int DONE = 0;
    static final int FAILED = 1;
    static final int HELD = 2;
    static final int NOTHING_NEW = 3;

    private static final String STATE_FILE = "state.json";
    // scripts/data-refresh.sh keeps each released store's sanity report under this store's name
    private static final String RELEASED_STORE = "released-store.bin";
    private static final String REPORT_FILE = "report.txt";
    private static final String MERGED_FILE = "merged-stations.tsv";
    private static final String LEFT_OUT_FILE = "left-out-trips.txt";
    private static final String HASHED_ZIPS_FILE = "hashed-zips.json";
    // With this many feeds failing, this machine's network is down rather than the publishers
    private static final double MAX_FAILED_SHARE = 0.5;

    private final FeedRegistry registry;
    private final RefreshDownloads downloads;
    private final GtfsStoreBuilder storeBuilder;
    private final StationSanity stationSanity;
    private final GtfsDirectory gtfsDirectory;

    // The refresh's folder: state, refused zips and the report
    @Value("${railradius.refresh.directory}")
    private Path directory;

    @Value("${railradius.gtfs.store-file}")
    private Path storeFile;

    // What the report tells the reader to type before release, back and accept
    @Value("${railradius.refresh.command}")
    private String scriptName;

    // What visitors get now; missing before the first deploy
    @Value("${railradius.refresh.served-store}")
    private Path servedStore;

    @Value("${railradius.search.engine-dir}")
    private String engineDirectory;

    // The app's beans the refresh needs, with all that they need; it starts without the rest
    static final Class<?>[] BEANS = {FeedRegistry.class, FeedDownloader.class, FeedGate.class, ThinningCheck.class,
            GtfsDirectory.class, GtfsParseConfig.class, GtfsFeedLoader.class, CountryLocator.class,
            BinaryCacheStore.class, StationSanity.class, StationDeduplicator.class, NetworkRegions.class,
            StationDisplayNames.class, EngineLimits.class, GtfsStoreBuilder.class, RefreshDownloads.class,
            DataRefresh.class};

    public static void main(String[] args) {
        int exitCode;
        try (ConfigurableApplicationContext context = new SpringApplicationBuilder(BEANS)
                .web(WebApplicationType.NONE).run(args)) {
            List<String> command = Stream.of(args).filter(arg -> !arg.startsWith("--")).toList();
            exitCode = context.getBean(DataRefresh.class).run(command, LocalDate.now());
        } catch (Exception e) {
            log.error("Data refresh failed: {}", FeedDownloader.withoutUrls(e.toString()));
            exitCode = FAILED;
        }
        System.exit(exitCode);
    }

    int run(List<String> command, LocalDate today) throws IOException, InterruptedException {
        List<String> arguments = command.subList(1, command.size());
        return switch (command.getFirst()) {
            case "feeds" -> updateFeeds(arguments, today);
            case "accept" -> accept(arguments.getFirst(), today);
            case "back" -> back(arguments.getFirst(), today);
            case "build" -> build(today);
            case "check" -> check(today);
            case "updates" -> updates(today);
            // The feed list was read when this process started, which ends it if a line can't be used
            case "list" -> DONE;
            default -> throw new IllegalArgumentException("Unknown command " + command.getFirst());
        };
    }

    /**
     * Checks the named feeds, or all with a download URL. There is something new when the zips are not the ones the
     * served store was built from, also if this run changed none: a store may not have been deployed, or undone.
     */
    int updateFeeds(List<String> only, LocalDate today) throws IOException, InterruptedException {
        RefreshState state = readState();
        downloads.servedBuild().ifPresent(served ->
                state.feeds().replaceAll((source, feed) -> feed.withoutChangesUntil(served.builtAt())));
        List<String> sources = only.isEmpty() ? registry.sources().stream().sorted().toList() : only;
        List<FeedSource> feeds = new ArrayList<>();
        for (String source : sources) {
            FeedSource feed = registry.of(source).orElseThrow(() ->
                    new IllegalArgumentException("No download URL for " + source));
            if (feed.holdOn(today).isEmpty()) feeds.add(feed);
        }
        RefreshState before = new RefreshState(Map.copyOf(state.feeds()));
        downloads.updateAll(feeds, zips(), state, directory.resolve(STATE_FILE), today);
        int failed = 0;
        int changed = 0;
        for (FeedSource feed : feeds) {
            RefreshState.Feed after = state.feed(feed.source());
            if (after.problem() != null && !after.held()) failed++;
            if (after.changes().size() > before.feed(feed.source()).changes().size()) changed++;
        }
        log.info("Feeds: {} checked, {} new versions in use, {} not downloaded", sources.size(), changed, failed);
        if (failed > MAX_FAILED_SHARE * sources.size()) return FAILED;
        Optional<BuildInfo> served = downloads.servedBuild();
        if (served.isEmpty()
                || !HashedZips.areOf(served.get(), zips(), directory.resolve(HASHED_ZIPS_FILE))) return DONE;
        write(new RefreshReport(today, scriptName, state, zipSources(), registry.all(), null, List.of(), List.of(),
                List.of())
                .nothingNew());
        return NOTHING_NEW;
    }

    private int accept(String source, LocalDate today) throws IOException {
        RefreshState state = readState();
        if (!Files.exists(downloads.heldZip(source))) {
            throw new IllegalArgumentException("No refused version of " + source);
        }
        RefreshState.Feed after = downloads.installHeld(source, state.feed(source), today, true);
        save(state, source, after);
        if (after.problem() == null) return DONE;
        log.warn("{} can't be used: {}", source, after.problem());
        return HELD;
    }

    /** Takes the version before the one in use back, which becomes a refused one. */
    private int back(String source, LocalDate today) throws IOException {
        Path inUse = gtfsDirectory.path().resolve(FeedFiles.zipName(source));
        Path previous = FeedDownloader.previousZip(inUse);
        if (!Files.exists(previous)) {
            throw new IllegalArgumentException("No earlier version of " + source + " in one zip; the parts of a feed "
                    + "of several zips go back one by one, with the server's zip command");
        }
        Path held = downloads.heldZip(source);
        Files.createDirectories(held.getParent());
        Files.move(inUse, held, StandardCopyOption.REPLACE_EXISTING);
        Files.move(previous, inUse);
        RefreshState state = readState();
        RefreshState.Feed feed = state.feed(source);
        save(state, source, new RefreshState.Feed(feed.urlKey(), feed.validators(), RefreshDownloads.PUT_BACK, today,
                true, List.of()));
        return DONE;
    }

    private RefreshState readState() {
        return RefreshState.read(directory.resolve(STATE_FILE));
    }

    private void save(RefreshState state, String source, RefreshState.Feed feed) throws IOException {
        state.feeds().put(source, feed);
        state.write(directory.resolve(STATE_FILE));
    }

    private int build(LocalDate today) throws IOException {
        // A failed save only logs, and would leave the store of the build before
        Files.deleteIfExists(storeFile);
        List<HashedZips.Zip> zips = HashedZips.list(zips());
        RailNetwork network = new RailNetwork();
        storeBuilder.build(gtfsDirectory.path(), network, new GtfsLoadProgress(), (int) today.toEpochDay());
        MovedStations.write(storeFile.resolveSibling(MERGED_FILE), network.mergedStopIds());
        Files.write(storeFile.resolveSibling(LEFT_OUT_FILE), network.leftOutTrips());
        if (!Files.exists(storeFile)) return FAILED;
        BuildInfo.read(BuildInfo.fileOf(storeFile)).ifPresent(built ->
                HashedZips.remember(directory.resolve(HASHED_ZIPS_FILE), built.sourceHash(), zips));
        return DONE;
    }

    /** Compares the built store with the served one, which may be missing at the first run. */
    int check(LocalDate today) throws IOException {
        List<String> feeds = zipSources();
        RefreshState state = readState();
        StoreComparison comparison = Files.exists(servedStore) ? compare(feeds, today) : null;
        RefreshReport report = new RefreshReport(today, scriptName, state, feeds, registry.all(), comparison,
                newFlags(), stationSanity.report().getUnusedOverrides(), leftOutTrips());
        write(report.text());
        return report.isHeld() ? HELD : DONE;
    }

    /** Beside the built store, for the release that follows. */
    private int updates(LocalDate today) throws IOException {
        new RefreshUpdates(NativeEngine.required(engineDirectory), directory).make(servedStore, storeFile, today);
        return DONE;
    }

    private void write(String report) throws IOException {
        Files.writeString(directory.resolve(REPORT_FILE), FeedDownloader.withoutUrls(report));
    }

    private StoreComparison compare(List<String> feeds, LocalDate today) throws IOException {
        Map<String, String> earlier = MovedStations.read(servedStore.resolveSibling(MovedStations.FILE_NAME));
        // A start that the served store already has under a new ID is searched under that one
        List<String> starts = new RefreshStarts().stationIds().stream()
                .map(start -> earlier.getOrDefault(start, start)).toList();
        StoreSummary before;
        try {
            before = servedSummary(starts, today);
        } catch (StoreSummary.UnusableStore e) {
            log.warn("Not compared", e);
            return StoreComparison.notCompared("not compared, as the served store can't be read (another format, "
                    + "or damaged)");
        }
        // The moved IDs need the new stations, and the journeys the starts' new IDs: old and new ones are asked for
        Map<String, String> merged = MovedStations.read(storeFile.resolveSibling(MERGED_FILE));
        TransitGraph built = StoreSummary.load(storeFile, today);
        StoreSummary stationsAfter = StoreSummary.of(built);
        Map<String, String> moved = MovedStations.between(before, stationsAfter, merged, earlier);
        // Before the searches: a store released although they failed keeps its old IDs working
        MovedStations.write(storeFile.resolveSibling(MovedStations.FILE_NAME), moved);
        StoreSummary after = stationsAfter.withJourneys(built,
                starts.stream().map(start -> moved.getOrDefault(start, start)).toList(), engineDirectory);
        Set<String> gone = before.idsNotIn(after);
        log.info("Old station IDs: {} now, {} of {} gone ones found again", moved.size(),
                gone.stream().filter(moved::containsKey).count(), gone.size());
        return StoreComparison.of(before, after, feeds, moved)
                .withCityStationsMissing(new CityRules().stationsNotServed(built, moved));
    }

    /** On its own, so that the served store is let go of before the new one is read. */
    private StoreSummary servedSummary(List<String> starts, LocalDate today) throws IOException {
        TransitGraph graph = StoreSummary.load(servedStore, today);
        return StoreSummary.of(graph).withJourneys(graph, starts, engineDirectory);
    }

    /** Of the build; empty after one by a version from before this list. */
    private List<String> leftOutTrips() throws IOException {
        Path file = storeFile.resolveSibling(LEFT_OUT_FILE);
        return Files.exists(file) ? Files.readAllLines(file) : List.of();
    }

    private List<String> newFlags() {
        // A server's deploy takes no report along: there the released one stands for the served store's
        SanityReportFile released = SanityReportFile.beside(directory.resolve(RELEASED_STORE));
        StationSanityReport before = (released.exists() ? released : SanityReportFile.beside(servedStore)).load();
        Set<String> known = new HashSet<>();
        before.getFlagged().forEach(flag -> known.add(flag.getStopId() + flag.getRule()));
        return stationSanity.report().getFlagged().stream()
                .filter(flag -> !known.contains(flag.getStopId() + flag.getRule()))
                .map(flag -> flag.getName() + " (" + flag.getStopId() + ", " + flag.getRule() + ")")
                .toList();
    }

    private List<String> zipSources() {
        return zips().stream().map(zip -> FeedFiles.source(zip.getFileName().toString())).toList();
    }

    private List<Path> zips() {
        return FeedFiles.zips(gtfsDirectory.path());
    }
}
