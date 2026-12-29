package com.railradius.service;

import com.railradius.config.GtfsParseConfig;
import com.railradius.dto.StationSanityReport;
import com.railradius.service.FeedDownloader.Fetched;
import com.railradius.service.FeedDownloader.Installation;
import com.railradius.service.FeedDownloader.Validators;
import com.railradius.service.FeedRegistry.FeedSource;
import com.railradius.service.FeedRegistry.FeedUrl;
import com.railradius.util.ContentVersion;
import com.railradius.util.FeedFiles;
import com.railradius.util.PartFiles;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Comparator;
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
 * {@code list} only reads the feed list.
 */
@Slf4j
@RequiredArgsConstructor
class DataRefresh {

    static final int DONE = 0;
    static final int FAILED = 1;
    static final int HELD = 2;
    static final int NOTHING_NEW = 3;

    private static final String STATE_FILE = "state.json";
    private static final String REPORT_FILE = "report.txt";
    private static final String MERGED_FILE = "merged-stations.tsv";
    private static final String LEFT_OUT_FILE = "left-out-trips.txt";
    private static final String PUT_BACK = "Put back by hand until the publisher has a newer version";
    // With this many feeds failing, this machine's network is down rather than the publishers
    private static final double MAX_FAILED_SHARE = 0.5;

    private final FeedRegistry registry;
    private final FeedDownloader downloader;
    private final GtfsStoreBuilder storeBuilder;
    private final StationSanity stationSanity;
    private final GtfsDirectory gtfsDirectory;

    // The refresh's folder: state, refused zips and the report
    @Value("${railradius.refresh.directory}")
    private Path directory;

    @Value("${railradius.gtfs.store-file}")
    private Path storeFile;

    @Value("${railradius.refresh.command}")
    private String command;

    // What visitors get now; missing before the first deploy
    @Value("${railradius.refresh.served-store}")
    private Path servedStore;

    @Value("${railradius.search.engine-dir}")
    private String engineDirectory;

    // The app's beans the refresh needs, with all that they need; it starts without the rest
    static final Class<?>[] BEANS = {FeedRegistry.class, FeedDownloader.class, FeedGate.class, ThinningCheck.class,
            GtfsDirectory.class, GtfsParseConfig.class, GtfsFeedLoader.class, CountryLocator.class,
            BinaryCacheStore.class, StationSanity.class, StationDeduplicator.class, NetworkRegions.class,
            StationDisplayNames.class, SearchLimits.class, GtfsStoreBuilder.class, DataRefresh.class};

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
        RefreshState state = RefreshState.read(directory.resolve(STATE_FILE));
        servedBuild().ifPresent(served ->
                state.feeds().replaceAll((source, feed) -> feed.withoutChangesUntil(served.builtAt())));
        List<String> sources = only.isEmpty() ? registry.sources().stream().sorted().toList() : only;
        int failed = 0;
        int changed = 0;
        for (String source : sources) {
            FeedSource feed = registry.of(source).orElseThrow(() ->
                    new IllegalArgumentException("No download URL for " + source));
            if (feed.holdOn(today).isPresent()) continue;
            RefreshState.Feed before = state.feed(source);
            RefreshState.Feed after = updateSafely(feed, before, today);
            state.feeds().put(source, after);
            // Written after each feed, so a run that is cut off loses nothing
            state.write(directory.resolve(STATE_FILE));
            if (after.problem() != null && !after.held()) failed++;
            if (after.changes().size() > before.changes().size()) changed++;
        }
        log.info("Feeds: {} checked, {} new versions in use, {} not downloaded", sources.size(), changed, failed);
        if (failed > MAX_FAILED_SHARE * sources.size()) return FAILED;
        byte[] zipsHash = ContentVersion.sha256(zips());
        if (servedBuild().filter(served -> served.isOf(zipsHash)).isEmpty()) return DONE;
        write(new RefreshReport(today, command, state, zipSources(), registry.all(), null, List.of(), List.of(),
                List.of())
                .nothingNew());
        return NOTHING_NEW;
    }

    /** Empty also if the file can't be read, as after a power cut: then a new store is built and brings another. */
    private Optional<BuildInfo> servedBuild() {
        try {
            return BuildInfo.read(BuildInfo.fileOf(servedStore));
        } catch (IOException e) {
            log.warn("No usable build info of the served store", e);
            return Optional.empty();
        }
    }

    /** One feed's trouble, such as a zip that can't be read, must not keep the others from being updated. */
    private RefreshState.Feed updateSafely(FeedSource feed, RefreshState.Feed before, LocalDate today)
            throws InterruptedException {
        try {
            return update(feed, before, today);
        } catch (IOException | RuntimeException e) {
            String problem = "Not updated: " + FeedDownloader.withoutUrls(e.toString());
            log.error("Feed {}: {}", feed.source(), problem);
            return withProblem(before, problem, before.held(), today);
        }
    }

    private RefreshState.Feed update(FeedSource feed, RefreshState.Feed last, LocalDate today)
            throws IOException, InterruptedException {
        Path held = heldZip(feed.source());
        // A run cut off after a zip was taken over leaves the state from before
        RefreshState.Feed before = last.held() && !Files.exists(held) ? withoutProblem(last) : last;
        Path download = PartFiles.partOf(held);
        Files.createDirectories(held.getParent());
        List<String> problems = new ArrayList<>();
        try {
            for (FeedUrl registered : feed.urls()) {
                FeedUrl url = registered.on(today);
                String urlKey = ContentVersion.of(url.url().getBytes(StandardCharsets.UTF_8));
                boolean known = urlKey.equals(before.urlKey());
                Fetched fetched = downloader.fetch(feed.source(), url, download,
                        known ? before.validators() : Validators.NONE);
                if (fetched.problem() != null) {
                    problems.add(fetched.problem());
                    continue;
                }
                if (PUT_BACK.equals(before.problem())
                        && (fetched.unchanged() || Files.mismatch(download, held) < 0)) return before;
                if (fetched.unchanged() && !before.held()) return withoutProblem(before);
                // A refused version is judged again: the zip in use has fewer days ahead every day
                if (!fetched.unchanged()) Files.move(download, held, StandardCopyOption.REPLACE_EXISTING);
                RefreshState.Feed asked = new RefreshState.Feed(urlKey, fetched.validators(), before.problem(),
                        before.problemSince(), true, before.changes());
                RefreshState.Feed after = installHeld(feed.source(), asked, today, false);
                if (after.problem() == null || feed.urls().getLast() == registered) return after;
                problems.add(after.problem());
            }
            return withProblem(before, String.join("; ", problems), before.held(), today);
        } finally {
            Files.deleteIfExists(download);
        }
    }

    private int accept(String source, LocalDate today) throws IOException {
        RefreshState state = RefreshState.read(directory.resolve(STATE_FILE));
        if (!Files.exists(heldZip(source))) throw new IllegalArgumentException("No refused version of " + source);
        RefreshState.Feed after = installHeld(source, state.feed(source), today, true);
        state.feeds().put(source, after);
        state.write(directory.resolve(STATE_FILE));
        if (after.problem() == null) return DONE;
        log.warn("{} can't be used: {}", source, after.problem());
        return HELD;
    }

    /** Takes the version before the one in use back, which becomes a refused one. */
    private int back(String source, LocalDate today) throws IOException {
        Path inUse = gtfsDirectory.path().resolve(FeedFiles.zipName(source));
        Path previous = previousZip(inUse);
        if (!Files.exists(previous)) {
            throw new IllegalArgumentException("No earlier version of " + source + " in one zip; the parts of a feed "
                    + "of several zips go back one by one, with the server's zip command");
        }
        Files.createDirectories(heldZip(source).getParent());
        Files.move(inUse, heldZip(source), StandardCopyOption.REPLACE_EXISTING);
        Files.move(previous, inUse);
        RefreshState state = RefreshState.read(directory.resolve(STATE_FILE));
        RefreshState.Feed feed = state.feed(source);
        state.feeds().put(source, new RefreshState.Feed(feed.urlKey(), feed.validators(), PUT_BACK, today, true,
                List.of()));
        state.write(directory.resolve(STATE_FILE));
        return DONE;
    }

    private RefreshState.Feed installHeld(String source, RefreshState.Feed feed, LocalDate today, boolean force)
            throws IOException {
        Path held = heldZip(source);
        Files.createDirectories(gtfsDirectory.path());
        Path inUse = gtfsDirectory.path().resolve(FeedFiles.zipName(source));
        if (Files.exists(inUse) && Files.mismatch(held, inUse) < 0) {
            // A server without validators sends the same zip each time
            Files.delete(held);
            return withoutProblem(feed);
        }
        Installation installation = downloader.install(source, held, inUse, today, force, this::isWorthKeeping);
        if (installation.problem() != null) {
            log.warn("Feed {} kept as it is: {}", source, installation.problem());
            return withProblem(feed, installation.problem(), true, today);
        }
        // Moved into place, except for a bundle, whose parts were
        Files.deleteIfExists(held);
        List<RefreshState.Change> changes = new ArrayList<>(feed.changes());
        installation.judged().forEach(judged -> changes.add(new RefreshState.Change(Instant.now(), judged.source(), force,
                judged.verdict().notes(), judged.verdict().comparison())));
        return new RefreshState.Feed(feed.urlKey(), feed.validators(), null, null, false, changes);
    }

    private static RefreshState.Feed withoutProblem(RefreshState.Feed feed) {
        return new RefreshState.Feed(feed.urlKey(), feed.validators(), null, null, false, feed.changes());
    }

    private static RefreshState.Feed withProblem(RefreshState.Feed feed, String problem, boolean held,
                                                 LocalDate today) {
        LocalDate since = feed.problemSince() == null ? today : feed.problemSince();
        return new RefreshState.Feed(feed.urlKey(), feed.validators(), problem, since, held, feed.changes());
    }

    /** Of several versions since the served store was built, only the one that is in it is worth going back to. */
    private boolean isWorthKeeping(Path replacedZip) {
        try {
            Instant inUseSince = Files.getLastModifiedTime(replacedZip).toInstant();
            return !Files.exists(previousZip(replacedZip))
                    || servedBuild().filter(served -> inUseSince.isAfter(served.builtAt())).isEmpty();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static Path previousZip(Path inUse) {
        return inUse.resolveSibling(FeedDownloader.PREVIOUS_DIRECTORY).resolve(inUse.getFileName());
    }

    private Path heldZip(String source) {
        return directory.resolve("held").resolve(FeedFiles.zipName(source));
    }

    private int build(LocalDate today) throws IOException {
        // A failed save only logs, and would leave the store of the build before
        Files.deleteIfExists(storeFile);
        RailNetwork network = new RailNetwork();
        storeBuilder.build(gtfsDirectory.path(), network, new GtfsLoadProgress(), (int) today.toEpochDay());
        MovedStations.write(storeFile.resolveSibling(MERGED_FILE), network.mergedStations());
        Files.write(storeFile.resolveSibling(LEFT_OUT_FILE), network.leftOutTrips());
        return Files.exists(storeFile) ? DONE : FAILED;
    }

    /** Compares the built store with the served one, which may be missing at the first run. */
    int check(LocalDate today) throws IOException {
        List<String> feeds = zipSources();
        RefreshState state = RefreshState.read(directory.resolve(STATE_FILE));
        StoreComparison comparison = null;
        if (Files.exists(servedStore)) {
            comparison = compare(feeds, today);
        }
        RefreshReport report = new RefreshReport(today, command, state, feeds, registry.all(), comparison,
                newFlags(), stationSanity.report().getUnusedOverrides(), leftOutTrips());
        write(report.text());
        return report.isHeld() ? HELD : DONE;
    }

    private void write(String report) throws IOException {
        Files.writeString(directory.resolve(REPORT_FILE), FeedDownloader.withoutUrls(report));
    }

    private StoreComparison compare(List<String> feeds, LocalDate today) throws IOException {
        List<String> starts = new RefreshStarts().stationIds();
        StoreSummary before = StoreSummary.read(servedStore, starts, today, engineDirectory);
        Path movedBefore = servedStore.resolveSibling(MovedStations.FILE_NAME);
        // The moved IDs need the new stations, and the new summary the starts' new IDs: old and new ones are asked for
        Map<String, String> merged = MovedStations.read(storeFile.resolveSibling(MERGED_FILE));
        StoreSummary stationsAfter = StoreSummary.read(storeFile, List.of(), today, engineDirectory);
        Map<String, String> moved =
                MovedStations.between(before, stationsAfter, merged, MovedStations.read(movedBefore));
        MovedStations.write(storeFile.resolveSibling(MovedStations.FILE_NAME), moved);
        StoreSummary after = StoreSummary.read(storeFile,
                starts.stream().map(start -> moved.getOrDefault(start, start)).toList(), today, engineDirectory);
        log.info("Old station IDs: {} now, {} of {} gone ones found again", moved.size(),
                before.idsNotIn(after).stream().filter(moved::containsKey).count(), before.idsNotIn(after).size());
        return StoreComparison.of(before, after, feeds, moved);
    }

    /** Of the build; empty after one by a version from before this list. */
    private List<String> leftOutTrips() throws IOException {
        Path file = storeFile.resolveSibling(LEFT_OUT_FILE);
        return Files.exists(file) ? Files.readAllLines(file) : List.of();
    }

    private List<String> newFlags() {
        StationSanityReport before = new StationSanity(null, new BinaryCacheStore(servedStore.toString())).report();
        Set<String> known = new HashSet<>();
        before.getFlagged().forEach(flag -> known.add(flag.getStopId() + flag.getRule()));
        return stationSanity.report().getFlagged().stream()
                .filter(flag -> !known.contains(flag.getStopId() + flag.getRule()))
                .map(flag -> flag.getName() + " (" + flag.getStopId() + ", " + flag.getRule() + ")")
                .toList();
    }

    private List<String> zipSources() throws IOException {
        return zips().stream().map(zip -> FeedFiles.source(zip.getFileName().toString())).toList();
    }

    /** In file name order, as a load reads them. */
    private List<Path> zips() throws IOException {
        Files.createDirectories(gtfsDirectory.path());
        try (Stream<Path> files = Files.list(gtfsDirectory.path())) {
            return files.filter(path -> FeedFiles.isZip(path.getFileName().toString()))
                    .sorted(Comparator.comparing(path -> path.getFileName().toString())).toList();
        }
    }
}
