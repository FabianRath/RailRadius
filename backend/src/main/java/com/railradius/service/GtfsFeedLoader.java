package com.railradius.service;

import com.railradius.dto.AppliedStationOverride;
import com.railradius.model.Station;
import com.railradius.service.RailTripReader.RailRoute;
import com.railradius.service.RailTripReader.RailTrip;
import com.railradius.util.FeedFiles;
import com.railradius.util.StopIds;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.io.File;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;
import java.util.stream.Collectors;
import java.util.zip.ZipFile;

/** Parses the rail part of every {@code gtfs_<source>.zip} in a directory into a {@link RailNetwork}. */
@Component
@Slf4j
public class GtfsFeedLoader {

    @Value("${railradius.gtfs.trip-batch-size:100000}")
    private int tripBatchSize;

    private final Executor feedParser;
    private final GtfsStopLoader stopLoader = new GtfsStopLoader();
    private final GtfsTripLoader tripLoader = new GtfsTripLoader();
    private final TrainNumberFeeds trainNumberFeeds = new TrainNumberFeeds();

    GtfsFeedLoader(@Qualifier("gtfsParseExecutor") Executor feedParser) {
        this.feedParser = feedParser;
    }

    /** False if the directory is missing or has no zip, as in a fresh checkout. */
    boolean hasFeeds(String directory) {
        return zipFiles(new File(directory)).length > 0;
    }

    private static File[] zipFiles(File dir) {
        File[] zipFiles = dir.listFiles((d, name) -> FeedFiles.isZip(name));
        if (zipFiles == null) return new File[0];
        Arrays.sort(zipFiles, Comparator.comparing(File::getName));
        return zipFiles;
    }

    /** The zips {@link #loadDirectory} reads, in the order it applies them. */
    static List<Path> zips(Path directory) {
        return Arrays.stream(zipFiles(directory.toFile())).map(File::toPath).toList();
    }

    /**
     * Returns the zips read, in the order they were read. todayEpochDay decides which feeds have expired and run on
     * a rolling calendar ({@link RollingCalendar}).
     */
    List<Path> loadDirectory(String directory, RailNetwork network, GtfsLoadProgress progress, int todayEpochDay) {
        File dir = new File(directory);
        if (!dir.isDirectory()) throw new IllegalStateException("GTFS directory not found: " + directory);
        File[] zipFiles = zipFiles(dir);
        if (zipFiles.length == 0) throw new IllegalStateException("No .zip files found in: " + directory);
        log.info("Found {} GTFS file(s):", zipFiles.length);
        for (File f : zipFiles) log.info("  - {}", f.getName());
        progress.feedsFound(zipFiles);

        List<CompletableFuture<ParsedFeed>> parsed = parseAll(zipFiles, todayEpochDay);
        // In file-name order, as each feed was once read straight into the network: same calls, same result (#137)
        for (int i = 0; i < zipFiles.length; i++) {
            File zipFile = zipFiles[i];
            progress.feedStarted(zipFile);
            try {
                if (parsed.get(i).join().applyTo(network) == 0) {
                    log.warn("{} added no rail connections to the graph; see the messages above", zipFile.getName());
                }
            } catch (Exception e) {
                log.error("Failed to load {}", zipFile.getName(), parseFailure(e));
            }
            parsed.set(i, null);
            progress.feedFinished(zipFile);
        }
        stopLoader.reportUnusedOverrides(
                network, Arrays.stream(zipFiles).map(f -> FeedFiles.source(f.getName())).toList());
        return Arrays.stream(zipFiles).map(File::toPath).toList();
    }

    /** Starts parsing every zip on the parse threads; the futures are in the order of the zips. */
    private List<CompletableFuture<ParsedFeed>> parseAll(File[] zipFiles, int todayEpochDay) {
        List<CompletableFuture<ParsedFeed>> parsed = new ArrayList<>();
        for (int i = 0; i < zipFiles.length; i++) {
            File zipFile = zipFiles[i];
            String counter = (i + 1) + "/" + zipFiles.length;
            parsed.add(CompletableFuture.supplyAsync(() -> parseFeed(zipFile, counter, todayEpochDay), feedParser));
        }
        return parsed;
    }

    /** What made a feed fail; an error such as running out of memory fails the whole load, as it always did. */
    private static Exception parseFailure(Exception e) {
        if (!(e instanceof CompletionException) || e.getCause() == null) return e;
        if (e.getCause() instanceof Error error) throw error;
        return (Exception) e.getCause();
    }

    /** Reads the feed from its zip without touching the network; counter is "i/n" for the log. */
    private ParsedFeed parseFeed(File zipFile, String counter, int todayEpochDay) {
        String source = FeedFiles.source(zipFile.getName());
        log.info("[{}] Loading: {} (source={})", counter, zipFile.getName(), source);
        long startMs = System.currentTimeMillis();
        try {
            ParsedFeed feed = readFeed(zipFile, source, todayEpochDay);
            log.info("[{}] Parsed {} in {} ms", counter, zipFile.getName(), System.currentTimeMillis() - startMs);
            return feed;
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private ParsedFeed readFeed(File file, String source, int todayEpochDay) throws IOException {
        try (ZipFile zipFile = new ZipFile(file)) {
            Map<String, RailRoute> routes = tripLoader.loadRoutes(zipFile, source);
            FeedClock clock = FeedClock.read(zipFile, (int) LocalDate.now(FeedClock.REFERENCE_ZONE).toEpochDay());
            Map<String, GtfsStopLoader.GtfsStop> stops = stopLoader.load(zipFile);
            StopNameTranslations translations = StopNameTranslations.load(zipFile);
            stopLoader.splitTwoLanguageNames(stops, source, translations);
            tripLoader.warnOfUnknownCutStops(stops, source);
            Map<String, NotRailRules.Rule> coachStops = tripLoader.coachStops(stops, source);
            Map<String, RailTrip> trips = tripLoader.loadTrips(zipFile, routes, source);
            tripLoader.dropPlaceholderTrips(trips, routes, source);
            Map<String, NotRailRules.Rule> notRailTrips = tripLoader.dropNotRailTrips(trips, routes, source);
            log.info("  Loaded {} rail routes, {} stops, {} rail trips ({} of not-rail agencies and routes dropped)",
                    routes.size(), stops.size(), trips.size(), notRailTrips.size());
            if (stops.isEmpty()) {
                log.error("  No stops loaded! Check stops.txt format");
                return ParsedFeed.unusable(List.of());
            }

            List<AppliedStationOverride> appliedOverrides = new ArrayList<>();
            Set<String> hiddenRawStops = stopLoader.applyOverrides(stops, source, translations, appliedOverrides);
            Map<String, Station> stations = new HashMap<>();
            StationNameCasing casing =
                    StationNameCasing.of(zipFile, stops.values().stream()
                            .map(GtfsStopLoader.GtfsStop::name).toList());
            Map<String, String> rawToCanonical =
                    stopLoader.buildStations(stops, source, clock, casing, translations, stations);
            log.info("  Stop ID mapping: {} raw IDs -> {} canonical IDs",
                    rawToCanonical.size(), rawToCanonical.values().stream().distinct().count());
            if (rawToCanonical.isEmpty()) {
                log.error("  No stop ID mappings created! Cannot build graph");
                return ParsedFeed.unusable(appliedOverrides);
            }
            Map<String, Set<String>> translatedNames =
                    GtfsStopLoader.translatedNames(translations, stops, rawToCanonical, stations);
            Map<String, ServiceDays> calendar = ServiceCalendarReader.load(zipFile);
            Optional<FeedTimespan> timespan = FeedTimespan.read(zipFile, source, calendar);
            int minRunningDays = timespan.map(FeedTimespan::validity).map(RareTrainFilter::minRunningDays)
                    .orElse(RareTrainFilter.MIN_RUNNING_DAYS);
            RareTrainFilter.dropRareTrains(zipFile, trips, calendar, rawToCanonical, minRunningDays);
            boolean expired = timespan.isPresent()
                    && timespan.get().validity().lastDay().toEpochDay() < todayEpochDay;
            Map<String, ServiceDays> services =
                    expired ? rolling(calendar, timespan.get(), todayEpochDay) : calendar;
            Map<String, ServiceDays> canonicalServices = new HashMap<>();
            Map<String, String> rawToCanonicalService =
                    GtfsTripLoader.canonicalServices(services, trips, source, canonicalServices);
            GtfsTripLoader.FeedTables tables = GtfsTripLoader.feedTables(
                    source, clock, routes, trips, canonicalServices, rawToCanonicalService,
                    rawToCanonical, stations, hiddenRawStops, notRailTrips, coachStops, new ConcurrentHashMap<>(),
                    TripFrequencies.load(zipFile, trips::containsKey));
            List<ParsedFeed.Trip> parsedTrips = tripLoader.loadStopTimes(zipFile, tables, tripBatchSize);
            return new ParsedFeed(appliedOverrides, timespan, minRunningDays, canonicalServices, stations, parsedTrips,
                    GtfsTripLoader.removedStations(tables), translatedNames,
                    SeatTransfers.ofParts(SeatTransfers.load(zipFile, source, trips.keySet()),
                            parsedTrips.stream().map(ParsedFeed.Trip::tripId).collect(Collectors.toSet())),
                    blocks(trips, source),
                    expired);
        }
    }

    /** Canonical trip ID -> block, for a feed whose trains are joined only with one ({@link TrainNumberFeeds}). */
    private Map<String, String> blocks(Map<String, RailTrip> trips, String source) {
        Map<String, String> blocks = new HashMap<>();
        if (!trainNumberFeeds.needsBlocks(source)) return blocks;
        trips.forEach((tripId, trip) -> {
            if (trip.blockId() != null) blocks.put(StopIds.of(source, tripId), trip.blockId());
        });
        return blocks;
    }

    /**
     * An expired feed's calendar as the theoretical mode rides it (#280). The zip in the GTFS directory is the
     * newest download of its feed, so an expired one has no current download.
     */
    private static Map<String, ServiceDays> rolling(Map<String, ServiceDays> calendar, FeedTimespan timespan,
                                                    int todayEpochDay) {
        LocalDate lastDay = timespan.validity().lastDay();
        log.info("  Expired on {}: its last 4 weeks repeat, in the theoretical mode only", lastDay);
        return RollingCalendar.repeated(calendar, (int) lastDay.toEpochDay(), todayEpochDay);
    }
}
