package com.railradius.service;

import com.railradius.dto.AppliedStationOverride;
import com.railradius.dto.RemovedStation;
import com.railradius.model.Connection;
import com.railradius.model.Station;
import com.railradius.service.RailTripReader.RailRoute;
import com.railradius.service.RailTripReader.RailTrip;
import com.railradius.util.Coordinates;
import com.railradius.util.FeedFiles;
import com.railradius.util.GtfsTime;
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
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;
import java.util.regex.Pattern;
import java.util.zip.ZipFile;

import static com.railradius.service.GtfsCsvReader.doubleField;
import static com.railradius.service.GtfsCsvReader.field;
import static com.railradius.service.GtfsCsvReader.intField;

/** Parses the rail part of every {@code gtfs_<source>.zip} in a directory into a {@link RailNetwork}. */
@Component
@Slf4j
public class GtfsFeedLoader {

    private static final int STOP_TIMES_PROGRESS_LOG_INTERVAL = 500_000;
    // ~150 m: same-name stops of one feed closer than this are one station
    private static final double SAME_NAME_STOP_RADIUS_DEG = 0.0015;
    // Between a trip's or service's ID and the amount its part's times move by, when its days move by several (#242)
    private static final String PART_SEPARATOR = "@";
    // Between a trip's ID and the number of its part, when a not-rail stop cuts it (#244)
    private static final String CUT_SEPARATOR = "~";
    // Between a headway trip's ID and the departure, in seconds, of one of its runs (#244)
    private static final String HEADWAY_SEPARATOR = "~h";
    // The hops into and out of one stop in the wrong place: more than this many impossible hops are placeholder times
    private static final int MAX_TOO_FAST_HOPS = 2;

    // Some feeds split one platform into separate arrival and departure stops
    private static final List<Pattern> ARRIVAL_DEPARTURE_PATTERNS = List.of(
        Pattern.compile("_ARRIVAL$",    Pattern.CASE_INSENSITIVE),
        Pattern.compile("_DEPARTURE$",  Pattern.CASE_INSENSITIVE),
        Pattern.compile("_ARR$",        Pattern.CASE_INSENSITIVE),
        Pattern.compile("_DEP$",        Pattern.CASE_INSENSITIVE),
        Pattern.compile("^ARRIVAL_",    Pattern.CASE_INSENSITIVE),
        Pattern.compile("^DEPARTURE_",  Pattern.CASE_INSENSITIVE),
        Pattern.compile("^ARR_",        Pattern.CASE_INSENSITIVE),
        Pattern.compile("^DEP_",        Pattern.CASE_INSENSITIVE)
    );

    @Value("${railradius.gtfs.trip-batch-size:100000}")
    private int tripBatchSize;

    private final Executor feedParser;

    private final TrainCategories trainCategories = new TrainCategories();
    private final StationOverrides overrides = new StationOverrides();
    private final NotRailRules notRailRules = new NotRailRules();
    private final FeedQualities feedQualities = new FeedQualities();
    private final RouteTypes routeTypes = new RouteTypes();
    private final TwoLanguageNames twoLanguageNames = new TwoLanguageNames();
    private final PlaceholderTrips placeholderTrips = new PlaceholderTrips();

    /** timeZone is the stop's {@code stop_timezone}, null if it has none. */
    private record GtfsStop(String stopId, String name, double lat, double lon, String parentStation,
                            String timeZone) {}

    private record GtfsStopTime(String stopId, int sequence, int arrivalSeconds, int departureSeconds) {}

    /**
     * The per-feed lookup tables that stop_times rows are resolved against. Routes and trips are rail only.
     * Stations are keyed by canonical ID and only enter the network once a rail trip uses them.
     * Services are those of the rail trips that the calendar knows, by raw ID.
     * notRailTrips are the trips a {@link NotRailRules} agency or route rule drops, by raw ID; notRailStops collects
     * the raw stops of every dropped trip with its rule, to report those no kept trip serves. services holds the days
     * of every canonical service ID, to which a trip moved onto the reference clock adds its own (#242).
     */
    private record FeedTables(String source, FeedClock clock, Map<String, RailRoute> routes,
                              Map<String, RailTrip> trips, Map<String, ServiceDays> services,
                              Map<String, String> rawToCanonicalService,
                              Map<String, String> rawToCanonicalStop, Map<String, Station> stations,
                              Set<String> hiddenRawStops, Map<String, NotRailRules.Rule> notRailTrips,
                              Map<String, NotRailRules.Rule> notRailStops, TripFrequencies frequencies) {}

    GtfsFeedLoader(@Qualifier("gtfsParseExecutor") Executor feedParser) {
        this.feedParser = feedParser;
    }

    /** False if the directory is missing or has no zip, as in a fresh checkout. */
    boolean hasFeeds(String directory) {
        return zipFiles(new File(directory)).length > 0;
    }

    private static File[] zipFiles(File dir) {
        File[] zipFiles = dir.listFiles((d, name) -> FeedFiles.isZip(name));
        return zipFiles == null ? new File[0] : zipFiles;
    }

    /**
     * Returns the zips read, in the order they were read. todayEpochDay decides which feeds have expired and run on
     * a rolling calendar ({@link RollingCalendar}).
     */
    List<Path> loadDirectory(String directory, RailNetwork network, GtfsLoadProgress progress, int todayEpochDay) {
        File dir = new File(directory);
        if (!dir.isDirectory()) {
            throw new IllegalStateException("GTFS directory not found: " + directory);
        }
        File[] zipFiles = zipFiles(dir);
        if (zipFiles.length == 0) {
            throw new IllegalStateException("No .zip files found in: " + directory);
        }
        Arrays.sort(zipFiles, Comparator.comparing(File::getName));
        log.info("Found {} GTFS file(s):", zipFiles.length);
        for (File f : zipFiles) {
            log.info("  - {}", f.getName());
        }
        progress.feedsFound(zipFiles);

        List<CompletableFuture<ParsedFeed>> parsed = parseAll(zipFiles, todayEpochDay);
        // In file-name order, as each feed was once read straight into the network: same calls, same result (#137)
        for (int i = 0; i < zipFiles.length; i++) {
            File zipFile = zipFiles[i];
            progress.feedStarted(zipFile);
            try {
                if (parsed.get(i).join().applyTo(network) == 0) {
                    log.warn("{} added no rail connections to the graph; see the messages above",
                            zipFile.getName());
                }
            } catch (Exception e) {
                log.error("Failed to load {}", zipFile.getName(), parseFailure(e));
            }
            parsed.set(i, null);
            progress.feedFinished(zipFile);
        }
        reportUnusedOverrides(network, Arrays.stream(zipFiles).map(f -> FeedFiles.source(f.getName())).toList());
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
            Map<String, RailRoute> routes = RailTripReader.loadRailRoutes(zipFile, source, trainCategories,
                    routeTypes, twoLanguageNames);
            FeedClock clock = FeedClock.read(zipFile, (int) LocalDate.now(FeedClock.REFERENCE_ZONE).toEpochDay());
            Map<String, GtfsStop> stops = loadStops(zipFile);
            StopNameTranslations translations = StopNameTranslations.load(zipFile);
            splitTwoLanguageNames(stops, source, translations);
            warnOfUnknownCutStops(stops, source);
            Map<String, RailTrip> trips = RailTripReader.loadRailTrips(zipFile, routes,
                    trainCategories.columnOf(source).orElse(null), feedQualities.of(source), source, twoLanguageNames);
            dropPlaceholderTrips(trips, routes, source);
            Map<String, NotRailRules.Rule> notRailTrips = dropNotRailTrips(trips, routes, source);
            log.info("  Loaded {} rail routes, {} stops, {} rail trips ({} of not-rail agencies and routes dropped)",
                    routes.size(), stops.size(), trips.size(), notRailTrips.size());
            if (stops.isEmpty()) {
                log.error("  No stops loaded! Check stops.txt format");
                return ParsedFeed.unusable(List.of());
            }

            List<AppliedStationOverride> appliedOverrides = new ArrayList<>();
            Set<String> hiddenRawStops = applyOverrides(stops, source, appliedOverrides);
            Map<String, Station> stations = new HashMap<>();
            StationNameCasing casing =
                    StationNameCasing.of(zipFile, stops.values().stream().map(GtfsStop::name).toList());
            Map<String, String> rawToCanonical = buildStations(stops, source, clock, casing, translations, stations);
            log.info("  Stop ID mapping: {} raw IDs -> {} canonical IDs",
                    rawToCanonical.size(), rawToCanonical.values().stream().distinct().count());
            if (rawToCanonical.isEmpty()) {
                log.error("  No stop ID mappings created! Cannot build graph");
                return ParsedFeed.unusable(appliedOverrides);
            }
            Map<String, Set<String>> translatedNames =
                    translatedNames(translations, stops, rawToCanonical, stations);
            Map<String, ServiceDays> calendar = ServiceCalendarReader.load(zipFile);
            // Before the rare trains are dropped: the update center reads the whole calendar too
            Optional<FeedTimespan> timespan = FeedTimespan.read(zipFile, source, calendar);
            RareTrainFilter.dropRareTrains(zipFile, trips, calendar, rawToCanonical);
            boolean expired = timespan.isPresent() && timespan.get().validity().lastDay().toEpochDay() < todayEpochDay;
            Map<String, ServiceDays> services = expired ? rolling(calendar, timespan.get(), todayEpochDay) : calendar;
            Map<String, ServiceDays> canonicalServices = new HashMap<>();
            Map<String, String> rawToCanonicalService = canonicalServices(services, trips, source, canonicalServices);
            FeedTables tables = new FeedTables(source, clock, routes, trips, canonicalServices, rawToCanonicalService,
                    rawToCanonical, stations, hiddenRawStops, notRailTrips, new ConcurrentHashMap<>(),
                    TripFrequencies.load(zipFile, trips.keySet()));
            List<ParsedFeed.Trip> parsedTrips = loadStopTimes(zipFile, tables);
            return new ParsedFeed(appliedOverrides, timespan, canonicalServices, stations, parsedTrips,
                    removedStations(tables), translatedNames, expired);
        }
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

    /**
     * Drops the trips {@code placeholder-trips.txt} names, by trip or by agency (#244); a trip the feed lacks is
     * stale, a WARN.
     */
    private void dropPlaceholderTrips(Map<String, RailTrip> trips, Map<String, RailRoute> routes, String source) {
        Set<String> namedTrips = placeholderTrips.tripsOf(source);
        Set<String> agencies = placeholderTrips.agenciesOf(source);
        if (namedTrips.isEmpty() && agencies.isEmpty()) return;
        int before = trips.size();
        List<String> unknown = namedTrips.stream().filter(tripId -> trips.remove(tripId) == null).sorted().toList();
        trips.values().removeIf(trip -> agencies.contains(routes.get(trip.routeId()).agencyId()));
        log.info("  Dropped {} trips with placeholder times (placeholder-trips.txt)", before - trips.size());
        if (!unknown.isEmpty()) log.warn("  placeholder-trips.txt names trips the feed lacks: {}", unknown);
    }

    /** A stop or edge rule naming a stop the feed lacks is stale: the feed renamed it, and its trips now run across. */
    private void warnOfUnknownCutStops(Map<String, GtfsStop> stops, String source) {
        List<String> unknown = notRailRules.namedStops(source).stream()
                .filter(stopId -> !stops.containsKey(stopId)).sorted().toList();
        if (!unknown.isEmpty()) {
            log.warn("  {} stop(s) that not-rail rules name are not in the feed: {}", unknown.size(), unknown);
        }
    }

    /**
     * Takes the trips of agencies and routes that {@code not-rail.txt} names out of trips and returns them with their
     * rule.
     */
    private Map<String, NotRailRules.Rule> dropNotRailTrips(Map<String, RailTrip> trips, Map<String, RailRoute> routes,
                                                            String source) {
        Map<String, NotRailRules.Rule> dropped = new HashMap<>();
        trips.entrySet().removeIf(entry -> {
            RailRoute route = routes.get(entry.getValue().routeId());
            Optional<NotRailRules.Rule> rule = route.operator() == null ? Optional.empty()
                    : notRailRules.ofAgency(source, route.operator());
            if (rule.isEmpty()) rule = notRailRules.ofRoute(source, route.name());
            rule.ifPresent(r -> dropped.put(entry.getKey(), r));
            return rule.isPresent();
        });
        return dropped;
    }

    /**
     * The stations of the stops that dropped trips served, in the order they were found: those that no kept trip
     * serves never enter the network, and are reported as removed ({@link ParsedFeed#applyTo}).
     */
    private static List<RemovedStation> removedStations(FeedTables tables) {
        List<RemovedStation> removed = new ArrayList<>();
        tables.notRailStops().forEach((rawStopId, rule) -> {
            String canonical = tables.rawToCanonicalStop().get(rawStopId);
            if (canonical == null) return;
            Station station = tables.stations().get(canonical);
            removed.add(RemovedStation.builder()
                    .stopId(canonical)
                    .name(station.getName())
                    .latitude(station.getLatitude())
                    .longitude(station.getLongitude())
                    .rule(rule.text())
                    .group(rule.group())
                    .build());
        });
        return removed;
    }

    /**
     * Puts the services of the rail trips into canonicalServices under canonical IDs and returns raw ID -> canonical
     * ID. A trip whose service is not in the calendar runs every day.
     */
    private static Map<String, String> canonicalServices(Map<String, ServiceDays> services,
                                                         Map<String, RailTrip> trips, String source,
                                                         Map<String, ServiceDays> canonicalServices) {
        Map<String, String> rawToCanonical = new HashMap<>();
        long tripsWithoutService = 0;
        for (RailTrip trip : trips.values()) {
            ServiceDays days = trip.serviceId() != null ? services.get(trip.serviceId()) : null;
            if (days == null) {
                tripsWithoutService++;
                continue;
            }
            String canonical = rawToCanonical.computeIfAbsent(trip.serviceId(), id -> StopIds.of(source, id));
            canonicalServices.put(canonical, days);
        }
        if (tripsWithoutService > 0) {
            log.warn("  {} of {} rail trips have no service in calendar.txt/calendar_dates.txt; they run every day",
                    tripsWithoutService, trips.size());
        }
        return rawToCanonical;
    }

    /**
     * canonical stop ID -> the translated names of its stops that differ from the station's name, with a stop's own
     * name where the station shows its English one instead.
     */
    private static Map<String, Set<String>> translatedNames(StopNameTranslations translations,
                                                            Map<String, GtfsStop> stops,
                                                            Map<String, String> rawToCanonical,
                                                            Map<String, Station> stations) {
        Map<String, Set<String>> translatedNames = new HashMap<>();
        rawToCanonical.forEach((rawId, canonical) -> {
            String stopName = stops.get(rawId).name();
            Set<String> names = translations.of(rawId, stopName);
            if (stopName != null && !stopName.equals(translations.displayName(rawId, stopName))) names.add(stopName);
            names.remove(stations.get(canonical).getName());
            if (!names.isEmpty()) translatedNames.computeIfAbsent(canonical, k -> new HashSet<>()).addAll(names);
        });
        log.info("  Translated names: {} stations", translatedNames.size());
        return translatedNames;
    }

    /** In a feed whose names hold two languages, each stop keeps its local name and gets the English one (#244). */
    private void splitTwoLanguageNames(Map<String, GtfsStop> stops, String source,
                                       StopNameTranslations translations) {
        stops.replaceAll((stopId, stop) -> twoLanguageNames.stopName(source, stop.name())
                .map(name -> {
                    if (name.english() != null) translations.addEnglish(stopId, name.english());
                    return new GtfsStop(stopId, name.local(), stop.lat(), stop.lon(), stop.parentStation(),
                            stop.timeZone());
                })
                .orElse(stop));
    }

    private Map<String, GtfsStop> loadStops(ZipFile zipFile) throws IOException {
        Map<String, GtfsStop> stops = new HashMap<>();
        try (GtfsCsvReader csv = GtfsCsvReader.open(zipFile, "stops.txt")) {
            int idCol = csv.column("stop_id");
            int nameCol = csv.column("stop_name");
            int latCol = csv.column("stop_lat");
            int lonCol = csv.column("stop_lon");
            int parentCol = csv.column("parent_station");
            int timeZoneCol = csv.column("stop_timezone");
            for (String[] row = csv.next(); row != null; row = csv.next()) {
                String stopId = field(row, idCol);
                if (stopId == null) continue;
                stops.put(stopId, new GtfsStop(stopId, field(row, nameCol), doubleField(row, latCol),
                        doubleField(row, lonCol), field(row, parentCol), field(row, timeZoneCol)));
            }
        }
        return stops;
    }

    /**
     * Applies {@code station-overrides.txt} to the feed's raw stops, before any merging: moves stops and drops hidden
     * ones, with the platforms whose parent station they are; checked and merged ones stay as they are here, only
     * recorded (the station merge folds the merged ones into their station, {@link StationDeduplicator}). Returns
     * the raw IDs of the dropped stops and adds what it did to applied.
     */
    private Set<String> applyOverrides(Map<String, GtfsStop> stops, String source,
                                       List<AppliedStationOverride> applied) {
        Set<String> hidden = new HashSet<>();
        for (GtfsStop stop : List.copyOf(stops.values())) {
            overrides.of(source, stop.stopId()).ifPresent(override -> {
                if (override.action() == StationOverrides.Action.HIDE) {
                    hidden.add(stop.stopId());
                } else if (override.action() == StationOverrides.Action.MOVE) {
                    stops.put(stop.stopId(), new GtfsStop(stop.stopId(), stop.name(), override.lat(), override.lon(),
                            stop.parentStation(), stop.timeZone()));
                }
                applied.add(applied(stop, source, override));
            });
        }
        for (GtfsStop stop : stops.values()) {
            if (stop.parentStation() != null && hidden.contains(stop.parentStation())) hidden.add(stop.stopId());
        }
        stops.keySet().removeAll(hidden);
        return hidden;
    }

    private static AppliedStationOverride applied(GtfsStop stop, String source, StationOverrides.Override override) {
        boolean moved = override.action() == StationOverrides.Action.MOVE;
        return AppliedStationOverride.builder()
                .stopId(canonicaliseStopId(stop.stopId(), source))
                .name(stop.name())
                .action(override.action().name().toLowerCase(Locale.ROOT))
                .feedLatitude(stop.lat())
                .feedLongitude(stop.lon())
                .latitude(moved ? override.lat() : null)
                .longitude(moved ? override.lon() : null)
                .mergedInto(override.mergeInto())
                .group(override.group())
                .build();
    }

    /**
     * A line for a loaded feed that matched no stop is stale (the feed renamed the stop) or mistyped: the stop it
     * fixes is wrong again. Lines for feeds not loaded, as in the dev data, are not reported.
     */
    private void reportUnusedOverrides(RailNetwork network, List<String> loadedSources) {
        Set<String> appliedIds = new HashSet<>();
        network.appliedOverrides().forEach(applied -> appliedIds.add(applied.getStopId()));
        List<String> unused = overrides.all().stream()
                .filter(override -> loadedSources.contains(override.source()))
                .filter(override -> !appliedIds.contains(canonicaliseStopId(override.rawStopId(), override.source())))
                .map(override -> override.source() + ":" + override.rawStopId())
                .sorted()
                .toList();
        unused.forEach(id -> log.warn("Station override for {} matched no stop", id));
        network.setUnusedOverrides(unused);
    }

    /**
     * Merges same-name stops close to each other, puts one station per merged group into {@code stations}
     * and returns raw stop ID -> canonical stop ID. Stops without coordinates are skipped. A station's time zone is
     * its stop's {@code stop_timezone}, else the feed's.
     */
    private Map<String, String> buildStations(Map<String, GtfsStop> stops, String source, FeedClock clock,
                                              StationNameCasing casing, StopNameTranslations translations,
                                              Map<String, Station> stations) {
        String feedZone = clock == FeedClock.REFERENCE ? null : clock.zone().getId();
        Map<String, GtfsStop> validStops = new LinkedHashMap<>();
        for (GtfsStop stop : stops.values()) {
            if (stop.lat() == 0.0 && stop.lon() == 0.0) continue;
            validStops.put(stop.stopId(), stop);
        }
        Map<String, String> rawToRepresentative = mergeStops(validStops);

        Map<String, String> rawToCanonical = new HashMap<>();
        for (GtfsStop stop : validStops.values()) {
            String representativeId = rawToRepresentative.getOrDefault(stop.stopId(), stop.stopId());
            GtfsStop representative = validStops.getOrDefault(representativeId, stop);
            String canonical = canonicaliseStopId(representativeId, source);
            Station station = stations.computeIfAbsent(canonical, id -> Station.builder()
                    .id(id)
                    .name(representative.name() != null
                            ? casing.apply(translations.displayName(representative.stopId(), representative.name()))
                            : id)
                    .latitude(representative.lat())
                    .longitude(representative.lon())
                    .parentStation(representative.parentStation() != null
                            ? canonicaliseStopId(representative.parentStation(), source) : null)
                    .timeZone(representative.timeZone() == null ? feedZone
                            : FeedClock.zoneOf(representative.timeZone()).map(ZoneId::getId).orElse(feedZone))
                    .build());
            // The station's own ID, so the stops merged into it don't each hold a copy (S16)
            rawToCanonical.put(stop.stopId(), station.getId());
        }
        log.info("  Stops: {} valid, {} unique after dedup, {} skipped (no coords)",
                validStops.size(), rawToRepresentative.values().stream().distinct().count(),
                stops.size() - validStops.size());
        return rawToCanonical;
    }

    /**
     * raw stop ID -> raw ID of its representative. A stop whose {@code parent_station} has coordinates joins the
     * parent, however far apart they are (B23); the remaining stops are merged by name and distance.
     */
    private Map<String, String> mergeStops(Map<String, GtfsStop> validStops) {
        Map<String, String> rawToParent = new HashMap<>();
        Map<String, GtfsStop> topLevelStops = new LinkedHashMap<>();
        for (GtfsStop stop : validStops.values()) {
            if (stop.parentStation() != null && validStops.containsKey(stop.parentStation())) {
                rawToParent.put(stop.stopId(), stop.parentStation());
            } else {
                topLevelStops.put(stop.stopId(), stop);
            }
        }
        Map<String, String> topLevelToRepresentative = mergeSameNameStops(topLevelStops);
        Map<String, String> rawToRepresentative = new HashMap<>();
        for (String stopId : validStops.keySet()) {
            String topLevelId = rawToParent.getOrDefault(stopId, stopId);
            rawToRepresentative.put(stopId, topLevelToRepresentative.getOrDefault(topLevelId, topLevelId));
        }
        return rawToRepresentative;
    }

    /** raw stop ID -> raw ID of the first (by ID) nearby stop with the same name. */
    private Map<String, String> mergeSameNameStops(Map<String, GtfsStop> validStops) {
        Map<String, List<GtfsStop>> byName = new HashMap<>();
        for (GtfsStop stop : validStops.values()) {
            if (stop.name() != null) {
                byName.computeIfAbsent(stop.name().trim(), k -> new ArrayList<>()).add(stop);
            }
        }
        Map<String, String> rawToRepresentative = new HashMap<>();
        for (List<GtfsStop> group : byName.values()) {
            group.sort(Comparator.comparing(GtfsStop::stopId));
            for (int i = 0; i < group.size(); i++) {
                GtfsStop candidate = group.get(i);
                rawToRepresentative.put(candidate.stopId(), candidate.stopId());
                for (int j = 0; j < i; j++) {
                    GtfsStop existing = group.get(j);
                    if (Coordinates.areNear(candidate.lat(), candidate.lon(), existing.lat(), existing.lon(),
                            SAME_NAME_STOP_RADIUS_DEG)) {
                        rawToRepresentative.put(candidate.stopId(), rawToRepresentative.get(existing.stopId()));
                        break;
                    }
                }
            }
        }
        return rawToRepresentative;
    }

    /** The kept trips, in the order they were read. */
    private List<ParsedFeed.Trip> loadStopTimes(ZipFile zipFile, FeedTables tables) throws IOException {
        if (GtfsCsvReader.findEntry(zipFile, "stop_times.txt").isEmpty()) {
            log.warn("  No stop_times.txt found");
            return List.of();
        }
        List<ParsedFeed.Trip> parsedTrips = new ArrayList<>();
        TripRowBatcher<GtfsStopTime> batcher =
                new TripRowBatcher<>(tripBatchSize, stopTimesByTrip -> addTrips(stopTimesByTrip, tables, parsedTrips));
        int railRowsRead = 0;
        int nonRailRowsSkipped = 0;
        try (GtfsCsvReader csv = GtfsCsvReader.open(zipFile, "stop_times.txt")) {
            int tripCol = csv.column("trip_id");
            int arrivalCol = csv.column("arrival_time");
            int departureCol = csv.column("departure_time");
            int stopCol = csv.column("stop_id");
            int sequenceCol = csv.column("stop_sequence");
            for (String[] row = csv.next(); row != null; row = csv.next()) {
                String tripId = field(row, tripCol);
                String stopId = field(row, stopCol);
                if (tripId == null || stopId == null) continue;
                NotRailRules.Rule notRail = tables.notRailTrips().get(tripId);
                if (notRail != null) {
                    tables.notRailStops().putIfAbsent(stopId, notRail);
                    continue;
                }
                if (!tables.trips().containsKey(tripId)) {
                    nonRailRowsSkipped++;
                    continue;
                }
                batcher.add(tripId, new GtfsStopTime(stopId,
                        intField(row, sequenceCol),
                        timeOrNone(field(row, arrivalCol)),
                        timeOrNone(field(row, departureCol))));

                if (++railRowsRead % STOP_TIMES_PROGRESS_LOG_INTERVAL == 0) {
                    log.info("  ... {} rail stop_times read ({} non-rail skipped), {} trips buffered",
                            railRowsRead, nonRailRowsSkipped, batcher.bufferedTripCount());
                }
            }
        }
        int edgesAdded = batcher.finish();
        log.info("  Trips: {}, edges: {}", batcher.tripCount(), edgesAdded);
        return parsedTrips;
    }

    /** Adds each buffered trip with its stop sequence and edges to parsedTrips. Returns the number of edges added. */
    private int addTrips(Map<String, List<GtfsStopTime>> stopTimesByTrip, FeedTables tables,
                         List<ParsedFeed.Trip> parsedTrips) {
        EdgeCounts counts = new EdgeCounts();
        for (Map.Entry<String, List<GtfsStopTime>> tripEntry : stopTimesByTrip.entrySet()) {
            List<GtfsStopTime> stopTimes = tripEntry.getValue();
            // A hidden stop is left out, so the trip runs straight from the stop before to the stop after
            stopTimes.removeIf(st -> tables.hiddenRawStops().contains(st.stopId()));
            Optional<NotRailRules.Rule> coach = coachRule(stopTimes, tables.source());
            if (coach.isPresent()) {
                stopTimes.forEach(st -> tables.notRailStops().putIfAbsent(st.stopId(), coach.get()));
                continue;
            }
            stopTimes.sort(Comparator.comparingInt(GtfsStopTime::sequence));
            stopTimes = withUntimedStopsFilled(stopTimes, tables);
            if (hasPlaceholderTimes(stopTimes, tables)) {
                counts.droppedTooFast++;
                log.debug("  Dropped trip {}: placeholder times, hops faster than any train", tripEntry.getKey());
                continue;
            }
            List<List<GtfsStopTime>> parts = cutAtNotRailStops(stopTimes, tables);
            String tripId = StopIds.of(tables.source(), tripEntry.getKey());
            List<Integer> departures = tables.frequencies().departuresOf(tripEntry.getKey());
            for (int i = 0; i < parts.size(); i++) {
                String partId = parts.size() == 1 ? tripId : tripId + CUT_SEPARATOR + (i + 1);
                RailTrip trip = tables.trips().get(tripEntry.getKey());
                if (departures.isEmpty()) {
                    addTrip(trip, partId, parts.get(i), tables, counts, parsedTrips);
                    continue;
                }
                // A trip run at headways (#244): once per departure, moved so that it leaves its first stop then
                int firstDepartureSeconds = stopTimes.getFirst().departureSeconds();
                for (int departureSeconds : departures) {
                    addTrip(trip, partId + HEADWAY_SEPARATOR + departureSeconds,
                            shifted(parts.get(i), departureSeconds - firstDepartureSeconds), tables, counts,
                            parsedTrips);
                }
            }
        }
        if (counts.droppedTooFast > 0) {
            log.warn("  Batch: {} trips dropped for placeholder times (hops faster than any train)",
                    counts.droppedTooFast);
        }
        if (counts.skippedNoMapping > 0 || counts.skippedSelfLoop > 0) {
            log.warn("  Batch: {} edges added, {} skipped (no mapping), {} skipped (self-loop)",
                    counts.added, counts.skippedNoMapping, counts.skippedSelfLoop);
        }
        return counts.added;
    }

    /** Counts of one batch's edges, which {@link #addTrip} adds to. */
    private static final class EdgeCounts {
        private int added;
        private int skippedNoMapping;
        private int skippedSelfLoop;
        private int droppedTooFast;
    }

    private static int timeOrNone(String time) {
        return time == null ? UntimedStops.NO_TIME : GtfsTime.parseSeconds(time);
    }

    /**
     * The trip's stops with the times of its untimed ones filled in ({@link UntimedStops}), without the stops before
     * its first or after its last timed one.
     */
    private static List<GtfsStopTime> withUntimedStopsFilled(List<GtfsStopTime> stopTimes, FeedTables tables) {
        if (stopTimes.stream().noneMatch(st -> st.arrivalSeconds() == UntimedStops.NO_TIME
                || st.departureSeconds() == UntimedStops.NO_TIME)) {
            return stopTimes;
        }
        int[] arrivals = stopTimes.stream().mapToInt(GtfsStopTime::arrivalSeconds).toArray();
        int[] departures = stopTimes.stream().mapToInt(GtfsStopTime::departureSeconds).toArray();
        double[] gapMeters = new double[stopTimes.size()];
        for (int i = 1; i < stopTimes.size(); i++) {
            double meters = hopMeters(stopTimes, i, tables);
            if (!Double.isNaN(meters)) gapMeters[i] = meters;
        }
        UntimedStops.fill(arrivals, departures, gapMeters);
        List<GtfsStopTime> filled = new ArrayList<>();
        for (int i = 0; i < stopTimes.size(); i++) {
            if (arrivals[i] == UntimedStops.NO_TIME) continue;
            GtfsStopTime st = stopTimes.get(i);
            filled.add(new GtfsStopTime(st.stopId(), st.sequence(), arrivals[i], departures[i]));
        }
        return filled;
    }

    /**
     * Whether the trip's times are placeholders (#244: Thailand's SRT expresses, one minute per stop over 600 km): more
     * hops between stops far apart than {@link #MAX_TOO_FAST_HOPS} take a time no train is that fast in. One stop in
     * the wrong place makes at most two such hops, and its trips stay for {@link StationSanity} to flag it.
     */
    private static boolean hasPlaceholderTimes(List<GtfsStopTime> stopTimes, FeedTables tables) {
        int tooFastHops = 0;
        for (int i = 1; i < stopTimes.size(); i++) {
            double distanceMeters = hopMeters(stopTimes, i, tables);
            if (Double.isNaN(distanceMeters)) continue;
            int seconds = stopTimes.get(i).arrivalSeconds() - stopTimes.get(i - 1).departureSeconds();
            if (StationSanity.fasterThanAnyTrain(distanceMeters, seconds) && ++tooFastHops > MAX_TOO_FAST_HOPS) {
                return true;
            }
        }
        return false;
    }

    /** Distance from the trip's stop before stop i to stop i, NaN if either is no station of the feed. */
    private static double hopMeters(List<GtfsStopTime> stopTimes, int i, FeedTables tables) {
        Station from = tables.stations().get(tables.rawToCanonicalStop().get(stopTimes.get(i - 1).stopId()));
        Station to = tables.stations().get(tables.rawToCanonicalStop().get(stopTimes.get(i).stopId()));
        if (from == null || to == null) return Double.NaN;
        return Coordinates.distanceMeters(from.getLatitude(), from.getLongitude(), to.getLatitude(), to.getLongitude());
    }

    /**
     * The trip's parts between the stops and edges that {@link NotRailRules} stop and edge rules name (#244), each
     * with at least two stops. The trip leaves no edge across such a stop or along such an edge, so its parts are
     * separate trips.
     */
    private List<List<GtfsStopTime>> cutAtNotRailStops(List<GtfsStopTime> stopTimes, FeedTables tables) {
        Map<String, NotRailRules.Rule> cutStops = notRailRules.cutStops(tables.source());
        List<List<GtfsStopTime>> parts = new ArrayList<>();
        List<GtfsStopTime> part = new ArrayList<>();
        for (GtfsStopTime st : stopTimes) {
            NotRailRules.Rule stopRule = cutStops.get(st.stopId());
            if (stopRule != null) {
                tables.notRailStops().putIfAbsent(st.stopId(), stopRule);
                if (part.size() >= 2) parts.add(part);
                part = new ArrayList<>();
                continue;
            }
            Optional<NotRailRules.Rule> edgeRule = part.isEmpty() ? Optional.empty()
                    : notRailRules.cutBetween(tables.source(), part.getLast().stopId(), st.stopId());
            if (edgeRule.isPresent()) {
                tables.notRailStops().putIfAbsent(part.getLast().stopId(), edgeRule.get());
                tables.notRailStops().putIfAbsent(st.stopId(), edgeRule.get());
                if (part.size() >= 2) parts.add(part);
                part = new ArrayList<>();
            }
            part.add(st);
        }
        if (part.size() >= 2) parts.add(part);
        return parts;
    }

    private static List<GtfsStopTime> shifted(List<GtfsStopTime> stopTimes, int shiftSeconds) {
        return stopTimes.stream().map(st -> new GtfsStopTime(st.stopId(), st.sequence(),
                st.arrivalSeconds() + shiftSeconds, st.departureSeconds() + shiftSeconds)).toList();
    }

    /** Adds one trip, or one part of a cut trip, with its stop sequence and edges to parsedTrips. */
    private static void addTrip(RailTrip trip, String tripId, List<GtfsStopTime> stopTimes, FeedTables tables,
                                EdgeCounts counts, List<ParsedFeed.Trip> parsedTrips) {
        if (stopTimes.size() < 2) return;
        List<String> stopSequence = new ArrayList<>();
        for (GtfsStopTime st : stopTimes) {
            String canonical = tables.rawToCanonicalStop().get(st.stopId());
            if (canonical != null) stopSequence.add(canonical);
        }
        if (stopSequence.size() < 2) return;
        List<Connection> connections = new ArrayList<>();
        for (int i = 0; i < stopTimes.size() - 1; i++) {
            GtfsStopTime from = stopTimes.get(i);
            GtfsStopTime to = stopTimes.get(i + 1);
            String fromCanonical = tables.rawToCanonicalStop().get(from.stopId());
            String toCanonical = tables.rawToCanonicalStop().get(to.stopId());
            if (fromCanonical == null || toCanonical == null) {
                counts.skippedNoMapping++;
                continue;
            }
            if (fromCanonical.equals(toCanonical)) {
                counts.skippedSelfLoop++;
                continue;
            }
            connections.add(Connection.builder()
                    .tripId(tripId)
                    .routeName(tables.routes().get(trip.routeId()).name())
                    .fromStopId(fromCanonical)
                    .toStopId(toCanonical)
                    .departureTimeSeconds(from.departureSeconds())
                    .arrivalTimeSeconds(to.arrivalSeconds())
                    .build());
            counts.added++;
        }
        addOnReferenceClock(new ParsedFeed.Trip(tripId, stopSequence, trip.info(),
                tables.rawToCanonicalService().get(trip.serviceId()), trip.quality(), connections), tables,
                parsedTrips);
    }

    /**
     * Adds the trip with its times moved onto the reference clock (#242): as it is, or once per part of its days that
     * moves by another amount, each with a trip ID and a service ID of its own.
     */
    private static void addOnReferenceClock(ParsedFeed.Trip trip, FeedTables tables,
                                            List<ParsedFeed.Trip> parsedTrips) {
        ServiceDays days = trip.serviceId() != null ? tables.services().get(trip.serviceId()) : ServiceDays.EVERY_DAY;
        List<FeedClock.Part> parts = tables.clock().parts(days);
        int earliestSeconds = trip.connections().stream()
                .mapToInt(c -> Math.min(c.getDepartureTimeSeconds(), c.getArrivalTimeSeconds())).min().orElse(0);
        for (FeedClock.Part feedPart : parts) {
            FeedClock.Part part = FeedClock.onReferenceClock(feedPart, earliestSeconds);
            if (part.shiftSeconds() == 0 && part.days() == days) {
                parsedTrips.add(trip);
                continue;
            }
            String tripId = parts.size() == 1 ? trip.tripId() : trip.tripId() + PART_SEPARATOR + part.shiftSeconds();
            parsedTrips.add(new ParsedFeed.Trip(tripId, trip.stopIds(), trip.info(),
                    partServiceId(trip.serviceId(), days, part, tables.services()), trip.quality(),
                    shifted(trip.connections(), tripId, part.shiftSeconds())));
        }
    }

    /** The service of a trip's part: the trip's own if the part runs on all its days, else one added for the part. */
    private static String partServiceId(String serviceId, ServiceDays ownDays, FeedClock.Part part,
                                        Map<String, ServiceDays> services) {
        if (serviceId == null || part.days() == ownDays) return serviceId;
        String partId = serviceId + PART_SEPARATOR + part.shiftSeconds();
        services.putIfAbsent(partId, part.days());
        return partId;
    }

    /** Copies of connections as trip tripId, with their times shiftSeconds later. */
    private static List<Connection> shifted(List<Connection> connections, String tripId, int shiftSeconds) {
        return connections.stream().map(c -> Connection.builder()
                .tripId(tripId)
                .routeName(c.getRouteName())
                .fromStopId(c.getFromStopId())
                .toStopId(c.getToStopId())
                .departureTimeSeconds(c.getDepartureTimeSeconds() + shiftSeconds)
                .arrivalTimeSeconds(c.getArrivalTimeSeconds() + shiftSeconds)
                .build()).toList();
    }

    /** The rule of the first coach stop the trip calls at: then it is a coach, not a train. */
    private Optional<NotRailRules.Rule> coachRule(List<GtfsStopTime> stopTimes, String source) {
        if (!notRailRules.hasStopPrefixRules(source)) return Optional.empty();
        return stopTimes.stream().map(st -> notRailRules.ofStop(source, st.stopId())).flatMap(Optional::stream)
                .findFirst();
    }

    private static String canonicaliseStopId(String rawId, String source) {
        String id = rawId.trim();
        boolean changed = true;
        while (changed) {
            changed = false;
            for (Pattern p : ARRIVAL_DEPARTURE_PATTERNS) {
                String replaced = p.matcher(id).replaceAll("");
                if (!replaced.equals(id)) {
                    id = replaced;
                    changed = true;
                }
            }
        }
        return StopIds.of(source, id);
    }
}
