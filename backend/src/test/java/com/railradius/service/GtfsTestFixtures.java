package com.railradius.service;

import com.railradius.model.Station;
import com.railradius.service.SearchRequestValidator.SearchRequest;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import tools.jackson.databind.ObjectMapper;
import org.springframework.test.util.ReflectionTestUtils;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.io.OutputStream;
import java.net.URISyntaxException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.LocalDate;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.Executor;
import java.util.concurrent.Executors;
import java.util.function.BinaryOperator;
import java.util.function.UnaryOperator;
import java.util.stream.IntStream;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/**
 * Builds a TransitGraph, or the RailNetwork it is built from, from the hand-written feeds in
 * src/test/resources/gtfs-mini. Each feed folder is zipped to gtfs_<source>.zip, where source is the folder name up to
 * the first '-' (so "alpha-fast-train" still loads as source "alpha").
 */
final class GtfsTestFixtures {

    private GtfsTestFixtures() {}

    /** A journey by value: {@link ServiceDays} compares its words by identity. */
    record JourneyValue(String startId, List<CompactResult.Ride> rides, int durationMinutes, boolean everyDay,
                        List<Integer> epochDays) {}

    static final int RAW_CACHE_MAX_ENTRIES = 100;
    private static final double THINNED_OUT_SHARE = 0.35;
    private static final int SEARCH_PERMITS = 2;
    private static final int MAX_QUEUED_SEARCHES = 6;
    // Feeds are parsed a few at a time, as in the app
    private static final int PARSE_THREADS = 3;
    private static final Executor PARALLEL_PARSE =
            Executors.newFixedThreadPool(PARSE_THREADS, Thread.ofPlatform().daemon().factory());
    // Made-up countries KA and LA around the kappa and lambda feeds, and DE, BE, GB and IE around the channel feed;
    // every other feed lies outside them
    private static final String BORDERS_FILE = "gtfs-mini/borders.geojson";
    // Before every fixture's first service day, so no day counts as past (B31)
    static final LocalDate TODAY = LocalDate.of(2026, 1, 1);
    // Tests that are not about the rate limit search as this client, with a budget no test can use up
    static final SearchAdmission.Client VISITOR = new SearchAdmission.Client("192.0.2.1", false);
    // The app's default: a client sets off at most one warm search in this many seconds
    static final long WARM_CLIENT_INTERVAL_SECONDS = 200;
    // Journeys with legs as they are: no track network (#110)
    static final TrackLines NO_TRACK_LINES = new TrackLines((TrackNetwork) null, 1);
    private static final int TEST_LANDSCAPE_CELLS = 64;
    private static final int UNLIMITED_SEARCH_BUDGET = 1_000_000;
    // Tests never save the usage counts: only the app does, on a schedule and at shutdown
    private static final String UNSAVED_USAGE_FILE = "never-saved-usage-counts.json";
    private static final String UNSAVED_START_FILE = "never-saved-start-counts.json";
    // Short, so tests that wait for a queued or joining search to check its client do not wait long
    private static final Duration WAIT_CHECK = Duration.ofMillis(50);

    static TransitGraph load(Path tempDir, String... feedFolders) throws IOException {
        return load(tempDir, TODAY, feedFolders);
    }

    /** The countries the graph covers in the mode today. */
    static List<String> countries(TransitGraph graph, NetworkMode mode) {
        int today = graph.todayEpochDay();
        return CoverageService.on(today, CoverageService.lastDays(graph.served(), today).get(mode)).getCountries();
    }

    /** The IDs of the stations the graph's station search finds for the query. */
    static List<String> found(TransitGraph graph, String query) {
        return new StationSearchIndex(graph).search(query, StationSearchIndex.MAX_LIMIT, NetworkMode.LIVE).stream()
                .map(Station::getId).toList();
    }

    /** Like {@link #load(Path, String...)}, with the given day as today. */
    static TransitGraph load(Path tempDir, LocalDate today, String... feedFolders) throws IOException {
        TransitGraph graph = TransitGraph.withToday(today);
        dataService(tempDir, graph, feedFolders).loadFromFiles();
        return graph;
    }

    /**
     * Like {@link #load(Path, String...)}, with the app's borders instead of the test ones, so the stations get real
     * regions and the browser data one file per region (#258).
     */
    static TransitGraph loadWithWorldBorders(Path tempDir, String... feedFolders) throws IOException {
        TransitGraph graph = TransitGraph.withToday(TODAY);
        dataService(tempDir, graph, reachabilityCache(graph), feedLoader(), new GtfsLoadProgress(),
                WorldBorders.LOCATOR, feedFolders).loadFromFiles();
        return graph;
    }

    /** Like {@link #load(Path, String...)}, with rail lines without timetable for the network reach (#297). */
    static TransitGraph loadWithUntimedLines(Path tempDir, UntimedLineData lines, String... feedFolders)
            throws IOException {
        TransitGraph graph = TransitGraph.withToday(TODAY);
        BinaryCacheStore.BinaryCacheData data = network(tempDir, feedFolders).servedData(graph.todayEpochDay());
        graph.serve(data, new UntimedLines(lines, countryLocator()).joinedTo(data.stations(), data.store()));
        return graph;
    }

    /** The feeds loaded and their stations merged, as a load of the app does before it builds the store. */
    static RailNetwork network(Path tempDir, String... feedFolders) throws IOException {
        return network(tempDir, countryLocator(), feedFolders);
    }

    /**
     * Like {@link #network(Path, String...)}, with the app's borders instead of the test ones, so each station lies
     * in the real country of its coordinates and its network gets a real region (#257).
     */
    static RailNetwork networkWithWorldBorders(Path tempDir, String... feedFolders) throws IOException {
        return network(tempDir, WorldBorders.LOCATOR, feedFolders);
    }

    private static RailNetwork network(Path tempDir, CountryLocator countryLocator, String... feedFolders)
            throws IOException {
        RailNetwork network = new RailNetwork();
        feedLoader().loadDirectory(zipFeeds(tempDir, feedFolders), network,
                new GtfsLoadProgress(), (int) TODAY.toEpochDay());
        StationSanity stationSanity = new StationSanity(countryLocator, binaryCacheStore(tempDir));
        StationDeduplicator deduplicator = new StationDeduplicator(countryLocator);
        stationSanity.publish(network,
                GtfsStoreBuilder.mergeStations(network, deduplicator, stationSanity, new NetworkRegions()));
        return network;
    }

    /** The info of the store trip with this ID; the served graph finds infos by trip index only (#35). */
    static Optional<TripInfo> tripInfo(ServedGraph served, String tripId) {
        TimetableStore store = served.store();
        return tripsOf(store, tripId).limit(1)
                .mapToObj(served::tripInfo)
                .flatMap(Optional::stream)
                .findFirst();
    }

    /** The store's trips with this ID, as their indexes. */
    static IntStream tripsOf(TimetableStore store, String tripId) {
        return IntStream.range(0, store.tripCount()).filter(trip -> store.tripId(trip).equals(tripId));
    }

    /** Per station of the result, the journey of its path. */
    static Map<String, JourneyValue> journeys(CompactResult result) {
        Map<String, JourneyValue> journeys = new HashMap<>();
        result.forEachStation((stationId, path) -> {
            CompactResult.Journey journey = result.journey(stationId);
            ServiceDays days = journey.rideList().runningDays();
            journeys.put(stationId, new JourneyValue(journey.startId(), journey.rideList().rides(),
                    journey.durationMinutes(), days == ServiceDays.EVERY_DAY, days.epochDays().boxed().toList()));
        });
        return journeys;
    }

    /** A GtfsDataService that loads the given feeds into the graph; nothing is loaded yet. */
    static GtfsDataService dataService(Path tempDir, TransitGraph graph, ReachabilityCache reachabilityCache,
                                       String... feedFolders) throws IOException {
        return dataService(tempDir, graph, reachabilityCache, feedLoader(), new GtfsLoadProgress(),
                countryLocator(), feedFolders);
    }

    /** Like {@link #dataService(Path, TransitGraph, ReachabilityCache, String...)}. */
    static GtfsDataService dataService(Path tempDir, TransitGraph graph, String... feedFolders) throws IOException {
        return dataService(tempDir, graph, reachabilityCache(graph), feedFolders);
    }

    /** Like {@link #dataService(Path, TransitGraph, String...)}, reporting its loads to the given progress. */
    static GtfsDataService dataService(Path tempDir, TransitGraph graph, GtfsLoadProgress loadProgress,
                                       String... feedFolders) throws IOException {
        return dataService(tempDir, graph, reachabilityCache(graph), feedLoader(), loadProgress,
                countryLocator(), feedFolders);
    }

    /** Like {@link #dataService(Path, TransitGraph, String...)}, parsing the feeds on feedParser. */
    static GtfsDataService dataService(Path tempDir, TransitGraph graph, Executor feedParser,
                                       String... feedFolders) throws IOException {
        return dataService(tempDir, graph, reachabilityCache(graph), new GtfsFeedLoader(feedParser, Optional.empty()),
                new GtfsLoadProgress(), countryLocator(), feedFolders);
    }

    private static GtfsDataService dataService(Path tempDir, TransitGraph graph, ReachabilityCache reachabilityCache,
                                               GtfsFeedLoader feedLoader, GtfsLoadProgress loadProgress,
                                               CountryLocator countryLocator, String... feedFolders)
            throws IOException {
        Path gtfsDir = zipFeeds(tempDir, feedFolders);
        GtfsDataService service = new GtfsDataService(graph,
                new GtfsStoreBuilder(feedLoader, new StationSanity(countryLocator, binaryCacheStore(tempDir)),
                        new StationDeduplicator(countryLocator), new NetworkRegions(), new StationDisplayNames(),
                        engineLimits(), binaryCacheStore(tempDir)),
                binaryCacheStore(tempDir), reachabilityCache, search(graph), loadProgress,
                servedSummaries(graph), browserDataStore(tempDir, graph),
                landscapeStore(tempDir, graph),
                mapNamesStore(tempDir, graph),
                NO_TRACK_LINES,
                new UntimedLines(UntimedLineData.EMPTY, countryLocator),
                new GtfsDirectory(gtfsDir.toString()));
        ReflectionTestUtils.setField(service, "collectGarbage", (Runnable) () -> { });
        return service;
    }

    /** Like {@link #dataService(Path, TransitGraph, String...)}, but its loads end as in the app. */
    static GtfsDataService collectingDataService(Path tempDir, TransitGraph graph, String... feedFolders)
            throws IOException {
        GtfsDataService service = dataService(tempDir, graph, feedFolders);
        ReflectionTestUtils.setField(service, "collectGarbage", (Runnable) System::gc);
        return service;
    }

    /** Zips the feed folders into tempDir/gtfs and returns that directory. */
    private static Path zipFeeds(Path tempDir, String... feedFolders) throws IOException {
        Path gtfsDir = Files.createDirectories(tempDir.resolve("gtfs"));
        for (String folder : feedFolders) {
            zipFeed(folder, gtfsDir.resolve(zipName(folder)));
        }
        return gtfsDir;
    }

    /** The zip a feed folder loads from: its source is the folder name up to the first '-'. */
    private static String zipName(String feedFolder) {
        return "gtfs_" + feedFolder.split("-")[0] + ".zip";
    }

    /**
     * Like {@link #load(Path, String...)} for one feed, with every file of the folder changed by edit first: for
     * tests that compare a feed with a slightly different version of itself.
     */
    static TransitGraph loadEdited(Path tempDir, String feedFolder, UnaryOperator<String> edit) throws IOException {
        Path edited = editedFolder(tempDir, feedFolder, (name, text) -> edit.apply(text));
        zipFolder(edited, Files.createDirectories(tempDir.resolve("gtfs")).resolve(zipName(feedFolder)));
        // No folders: the data service loads the zip already in tempDir/gtfs
        return load(tempDir);
    }

    /** A copy of the feed folder's files in a new folder under tempDir, each passed through edit (file name, text). */
    static Path editedFolder(Path tempDir, String feedFolder, BinaryOperator<String> edit) throws IOException {
        Path edited = Files.createTempDirectory(Files.createDirectories(tempDir), feedFolder);
        try (Stream<Path> files = Files.list(resource("gtfs-mini/" + feedFolder))) {
            for (Path file : files.toList()) {
                String name = file.getFileName().toString();
                Files.writeString(edited.resolve(name), edit.apply(name, Files.readString(file)));
            }
        }
        return edited;
    }

    /** Like {@link #editedFolder}, as a new zip under tempDir. */
    static Path editedZip(Path tempDir, String feedFolder, BinaryOperator<String> edit) throws IOException {
        Path folder = editedFolder(tempDir, feedFolder, edit);
        Path zip = Files.createTempFile(tempDir, feedFolder, ".zip");
        zipFolder(folder, zip);
        return zip;
    }

    /** A zip of a feed written inline, as file name and text of each of its files. */
    static Path zipOf(Path tempDir, Map<String, String> files) throws IOException {
        Path folder = Files.createDirectory(tempDir.resolve("feed"));
        for (Map.Entry<String, String> file : files.entrySet()) {
            Files.writeString(folder.resolve(file.getKey()), file.getValue());
        }
        Path zip = tempDir.resolve("feed.zip");
        zipFolder(folder, zip);
        return zip;
    }

    private static GtfsFeedLoader feedLoader() {
        return new GtfsFeedLoader(PARALLEL_PARSE, Optional.empty());
    }

    /** The station sanity check that a {@link #dataService} or {@link #network} in tempDir reports to. */
    static StationSanity stationSanity(Path tempDir) throws IOException {
        return new StationSanity(countryLocator(), binaryCacheStore(tempDir));
    }

    static CountryLocator countryLocator() throws IOException {
        return new CountryLocator(Files.newInputStream(resource(BORDERS_FILE)));
    }

    /** The app's borders of the whole world, not the made-up test ones. */
    static CountryLocator worldCountryLocator() {
        return WorldBorders.LOCATOR;
    }

    /** The thinned-out rule with the app's default share. */
    static ThinningCheck thinningCheck() {
        return new ThinningCheck(THINNED_OUT_SHARE);
    }

    static FeedGate feedGate() throws IOException {
        return new FeedGate(thinningCheck(), countryLocator());
    }

    /** The binary cache store that a {@link #dataService} in tempDir writes to. */
    static BinaryCacheStore binaryCacheStore(Path tempDir) {
        return new BinaryCacheStore(tempDir.resolve("gtfs-store.bin").toString());
    }

    /** The browser data store a {@link #dataService} in tempDir builds into, on the caller's thread (no Spring). */
    static BrowserDataStore browserDataStore(Path tempDir, TransitGraph graph) {
        // Making the updates itself, as on the mini profile
        return browserDataStore(tempDir, graph, tempDir.resolve(UpdateBundle.FILE_NAME), true);
    }

    static BrowserDataStore browserDataStore(Path tempDir, TransitGraph graph, Path bundle, boolean updatesAtLoad) {
        // No Brotli tool, as on a developer's Windows: the files are gzipped only
        return new BrowserDataStore(graph, tempDir.resolve("browser-data"), EngineHolder.ENGINE,
                new BrotliTool(List.of("no-such-brotli"), Duration.ofSeconds(1)), bundle, updatesAtLoad);
    }

    /** The served graph's landscape, without track data. */
    static LandscapeNetwork landscapeNetwork(TransitGraph graph) {
        return LandscapeNetwork.of(graph.served(), graph.todayEpochDay(), NO_TRACK_LINES);
    }

    /** With a grid of few cells, as every load builds the landscape; without a water mask. */
    static LandscapeStore landscapeStore(Path tempDir, TransitGraph graph) {
        return new LandscapeStore(graph, NO_TRACK_LINES, new ObjectMapper(),
                tempDir.resolve("landscape"), tempDir.resolve("water-mask.bin"), TEST_LANDSCAPE_CELLS);
    }

    /** The names by area a {@link #dataService} in tempDir builds, without name data, on the caller's thread. */
    static MapNamesStore mapNamesStore(Path tempDir, TransitGraph graph) {
        return new MapNamesStore(graph, new JsonMapper(), tempDir.resolve("map-names"),
                () -> new StationNameLocalizer(StationNameData.EMPTY));
    }

    /** Summaries without name data, built on the caller's thread (no Spring). */
    static ServedSummaries servedSummaries(TransitGraph graph) {
        return new ServedSummaries(graph, new JsonMapper(),
                () -> new StationNameLocalizer(StationNameData.EMPTY), noNetworkLayout());
    }

    static NetworkLayouts noNetworkLayout() {
        return new NetworkLayouts(Path.of("target/test-data-none/graph-layout.tsv.gz"),
                Path.of("target/test-data-none/moved-stations.tsv"));
    }

    /** A ReachabilityService wired like in the app, without warming. */
    static ReachabilityService reachabilityService(TransitGraph graph) {
        return reachabilityService(graph, reachabilityCache(graph));
    }

    static ReachabilityService reachabilityService(TransitGraph graph, ReachabilityCache cache) {
        return reachabilityService(graph, cache, admission(graph, cache));
    }

    static ReachabilityService reachabilityService(TransitGraph graph, ReachabilityCache cache,
                                                   SearchRateLimiter rateLimiter) {
        return reachabilityService(graph, cache,
                admission(graph, cache, defaultGate(), rateLimiter, NativeReachabilitySearch.NO_DEADLINE));
    }

    static ReachabilityService reachabilityService(TransitGraph graph, ReachabilityCache cache,
                                                   SearchAdmission admission) {
        return reachabilityService(graph, cache, admission, Thread::startVirtualThread);
    }

    /** Sends each round's stations on roundSender; the app sends them on another thread. */
    static ReachabilityService reachabilityService(TransitGraph graph, ReachabilityCache cache,
                                                   SearchAdmission admission, Executor roundSender) {
        return reachabilityService(graph, admission, new ReachabilityWarmer(cache, admission, false, 0,
                WARM_CLIENT_INTERVAL_SECONDS, new SimpleMeterRegistry()), roundSender);
    }

    static ReachabilityService reachabilityService(TransitGraph graph, SearchAdmission admission,
                                                   ReachabilityWarmer warmer, Executor roundSender) {
        return reachabilityService(graph, admission, warmer, noMapNames(graph), roundSender);
    }

    private static ReachabilityService reachabilityService(TransitGraph graph, SearchAdmission admission,
                                                           ReachabilityWarmer warmer, MapNamesStore mapNames,
                                                           Executor roundSender) {
        return new ReachabilityService(admission, warmer, new JourneyLegBuilder(), NO_TRACK_LINES,
                new SearchRequestValidator(graph), graph,
                usageCounts(graph, unlimitedRateLimiter(), UNSAVED_USAGE_FILE), mapNames, roundSender);
    }

    /** A ReachabilityService as {@link #reachabilityService(TransitGraph)}, numbering stations by these files. */
    static ReachabilityService reachabilityService(TransitGraph graph, MapNamesStore mapNames) {
        ReachabilityCache cache = reachabilityCache(graph);
        SearchAdmission admission = admission(graph, cache);
        ReachabilityWarmer warmer = new ReachabilityWarmer(cache, admission, false, 0, WARM_CLIENT_INTERVAL_SECONDS,
                new SimpleMeterRegistry());
        return reachabilityService(graph, admission, warmer, mapNames, Runnable::run);
    }

    /** The names by area of a server that has built none. */
    static MapNamesStore noMapNames(TransitGraph graph) {
        return mapNamesStore(Path.of("target/test-data-none"), graph);
    }

    /** Usage counts saved to usageFile when a test calls save, with start counts that are never saved. */
    static UsageCounts usageCounts(TransitGraph graph, SearchRateLimiter rateLimiter, String usageFile) {
        return new UsageCounts(graph, rateLimiter, new SearchRequestValidator(graph),
                new StartCounts(graph, UNSAVED_START_FILE), usageFile);
    }

    /** A cache that serves only results searched on the graph's served graph now. */
    static ReachabilityCache reachabilityCache(TransitGraph graph) {
        return reachabilityCache(graph, RAW_CACHE_MAX_ENTRIES);
    }

    static ReachabilityCache reachabilityCache(TransitGraph graph, int rawMaxEntries) {
        return new ReachabilityCache(graph, rawMaxEntries, new SimpleMeterRegistry());
    }

    /** Admission with the app's gate, no deadline (so a slow test machine never stops a search) and no budget limit. */
    static SearchAdmission admission(TransitGraph graph, ReachabilityCache cache) {
        return admission(graph, cache, defaultGate());
    }

    static SearchAdmission admission(TransitGraph graph, ReachabilityCache cache, SearchGate gate) {
        return admission(graph, cache, gate, unlimitedRateLimiter(), NativeReachabilitySearch.NO_DEADLINE);
    }

    static SearchAdmission admission(TransitGraph graph, ReachabilityCache cache, SearchGate gate,
                                     SearchRateLimiter rateLimiter, Duration deadline) {
        return admission(graph, cache, gate, rateLimiter, deadline, new SimpleMeterRegistry());
    }

    static SearchAdmission admission(TransitGraph graph, ReachabilityCache cache, SearchGate gate,
                                     SearchRateLimiter rateLimiter, Duration deadline, MeterRegistry meters) {
        return new SearchAdmission(cache, search(graph), new NetworkReachSearch(graph), rateLimiter, gate, deadline,
                WAIT_CHECK, meters);
    }

    static SearchGate gate(int permits, int maxQueued) {
        return new SearchGate(permits, maxQueued, WAIT_CHECK);
    }

    private static SearchGate defaultGate() {
        return gate(SEARCH_PERMITS, MAX_QUEUED_SEARCHES);
    }

    static SearchRateLimiter unlimitedRateLimiter() {
        return new SearchRateLimiter(UNLIMITED_SEARCH_BUDGET, UNLIMITED_SEARCH_BUDGET);
    }

    /** The search on the engine's library, which {@code scripts/engine.sh build} makes (#273). */
    static NativeReachabilitySearch search(TransitGraph graph) {
        return new NativeReachabilitySearch(graph, EngineHolder.ENGINE, SEARCH_PERMITS);
    }

    /** The live search over the next 4 weeks with the API's default waits (0-180 min) and no deadline. */
    static CompactResult liveResult(TransitGraph graph, String startId, int maxTransfers) {
        return search(graph).search(liveOptions(startId, maxTransfers), NativeReachabilitySearch.NO_DEADLINE,
                roundPaths -> { });
    }

    /** A search request as the API gets it, with the default mode and horizon. */
    static SearchRequest request(String start, int maxTransfers, int minTransferMins, int maxTransferMins,
                                 Double maxJourneyHours) {
        return new SearchRequest(start, maxTransfers, minTransferMins, maxTransferMins, maxJourneyHours, null, null);
    }

    /** A live search over the next 4 weeks with the API's default waits (0-180 min). */
    static SearchOptions liveOptions(String startId, int maxTransfers) {
        return new SearchOptions(startId, maxTransfers, 0, 180, NetworkMode.LIVE, SearchHorizon.FOUR_WEEKS);
    }

    static NativeEngine nativeEngine() {
        return EngineHolder.ENGINE;
    }

    static EngineLimits engineLimits() {
        return new EngineLimits(EngineHolder.ENGINE);
    }

    // Parsed once, as the file is large
    private static final class WorldBorders {
        private static final CountryLocator LOCATOR = new CountryLocator();
    }

    // Loaded once, at the first search of the run
    private static final class EngineHolder {
        // Relative to backend/, where Maven runs the tests
        private static final NativeEngine ENGINE = NativeEngine.required("../engine/target/release");
    }

    /** Zips the gtfs-mini feed folder to {@code zipFile}. */
    static void zipFeed(String feedFolder, Path zipFile) throws IOException {
        zipFolder(resource("gtfs-mini/" + feedFolder), zipFile);
    }

    /** Like {@link #zipFeed}, with every file inside {@code entryFolder} instead of at the top level (B35). */
    static void zipFeedInFolder(String feedFolder, Path zipFile, String entryFolder) throws IOException {
        zipFolder(resource("gtfs-mini/" + feedFolder), zipFile, entryFolder + "/");
    }

    static Path resource(String name) {
        try {
            return Path.of(GtfsTestFixtures.class.getClassLoader().getResource(name).toURI());
        } catch (URISyntaxException | NullPointerException e) {
            throw new IllegalStateException("Test resource not found: " + name, e);
        }
    }

    static void zipFolder(Path folder, Path zipFile) throws IOException {
        zipFolder(folder, zipFile, "");
    }

    private static void zipFolder(Path folder, Path zipFile, String entryPrefix) throws IOException {
        try (OutputStream out = Files.newOutputStream(zipFile);
             ZipOutputStream zip = new ZipOutputStream(out);
             Stream<Path> files = Files.list(folder)) {
            for (Path file : (Iterable<Path>) files.filter(p -> p.toString().endsWith(".txt"))::iterator) {
                zip.putNextEntry(new ZipEntry(entryPrefix + file.getFileName()));
                Files.copy(file, zip);
                zip.closeEntry();
            }
        }
    }
}
