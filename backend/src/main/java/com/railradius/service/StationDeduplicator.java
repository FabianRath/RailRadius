package com.railradius.service;

import com.railradius.dto.AppliedStationOverride;
import com.railradius.model.Station;
import com.railradius.util.Coordinates;
import com.railradius.util.StopIds;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.function.Predicate;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * Merges stations that are the same place after all feeds are loaded. The rules run in this order, each on the
 * stations the earlier ones left:
 * <ol>
 *   <li>stops of the same name within one feed, also where a feed lists a station's platforms, tracks or sides as stops
 *       of their own ("Adelaide (Platform 1)" and "Adelaide (Platform 2)" become one "Adelaide") or adds the word for
 *       station to one of them ("Xanten" and "Xanten, Bahnhof");</li>
 *   <li>stops with the same German-style station number (DHID, {@code de:08111:6115}) close to each other: main hall
 *       and underground platforms;</li>
 *   <li>stations of different feeds with the same station code ({@link StationCodes}) up to a few km apart, as one
 *       feed's coordinates can be that far off;</li>
 *   <li>stations of different feeds near each other with similar names ({@link StationNameMatcher}), or very near
 *       each other where one name has all the other's words, the most similar names first;</li>
 *   <li>stations of different feeds near each other that share trains ({@link SharedTrainMatcher}): needs rules 3
 *       and 4 first, as it compares neighbouring stations;</li>
 *   <li>a feed's stops abroad folded into the local feed's station ({@link ForeignStopSnapper}).</li>
 * </ol>
 * Each rule takes its best pair first: the nearest, in rule 4 the most similar names. {@link StationMerges} keeps two
 * stations apart that one trip calls at. In rules 1 to 5 the better connected station survives, in rule 6 the local
 * one. Last, the {@code merge} lines of {@code station-overrides.txt} fold a stop into the station they name, which
 * survives whatever the rules decided.
 */
@Component
@Slf4j
@RequiredArgsConstructor
public class StationDeduplicator {

    private static final double SAME_NAME_MAX_DISTANCE_METERS = 220;
    // "Warszawa Zachodnia (Peron 9)" says which station it belongs to, so it may lie farther off: 307 m there
    private static final double PLATFORM_MAX_DISTANCE_METERS = 500;
    // ~500 m
    private static final double CROSS_BORDER_RADIUS_DEG = 0.005;
    // Cross-border candidates are bucketed into ~1 km cells; only neighbouring cells are compared
    static final double CROSS_BORDER_CELL_SIZE_DEG = 0.01;
    // 0.4 still accepts "Paris Gare du Nord" vs "Paris Nord (FR)"
    private static final double CROSS_BORDER_MIN_NAME_SIMILARITY = 0.4;
    // ~100 m. "Split" and "Split željeznički kolodvor" are one station, but Cotral's "Viterbo" and Trenitalia's
    // "Viterbo Porta Fiorentina", 126 m apart, are two
    private static final double CONTAINED_NAME_RADIUS_DEG = 0.001;
    // The farthest true match on the full data is 3.8 km (Cavaria, Trenord / Swiss feed); a false one, the
    // Austrian numbers that repeat per state, is 160 km and more
    private static final double SAME_CODE_MAX_DISTANCE_METERS = 5000;
    // Stuttgart's and Leipzig's underground platforms lie 260-280 m from the main hall; stops of one number farther
    // apart are other places of it, such as a bus station
    private static final double SAME_NUMBER_MAX_DISTANCE_METERS = 500;
    private static final Pattern STATION_WORD_SUFFIX = Pattern.compile(
            "[\\s,]+(?:Bahnhof|Bhf|Bf|vasútállomás|railway station|station)\\.?$",
            Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE);
    // de:08111:6115 in de:08111:6115:1:2, also Austria's at:47:3883; the Swiss ch:1:... IDs are another scheme
    private static final Pattern STATION_NUMBER = Pattern.compile("([a-z]{2}:\\d{2,}:[^:]+)(?::.*)?");

    private final CountryLocator countryLocator;
    private final StationCodes stationCodes = new StationCodes();

    /** Needs the stations' countries ({@link #assignCountries}). */
    void deduplicate(RailNetwork network) {
        log.info("=== Station deduplication ===");
        UtcStations.giveLocalZones(network.stations());
        // In ID order: the network's own order is that of a hash map
        List<Station> stations = network.stations().stream().sorted(Comparator.comparing(Station::getId)).toList();
        StationCalls calls = new StationCalls(network);
        StationMerges merges = new StationMerges(network, calls);
        mergeWithinFeedDuplicates(stations, merges);
        mergeSameStationNumbers(stations, merges);
        mergeSameStationCodes(stations, merges);
        List<StationPair> candidates = crossBorderCandidates(stations);
        StationNameMatcher nameMatcher = new StationNameMatcher();
        mergeSimilarNames(candidates, nameMatcher, merges);
        mergeSharedTrains(network, new SharedTrainMatcher(calls), candidates, nameMatcher, merges);
        int snapped = ForeignStopSnapper.snap(stations,
                station -> calls.isPassengerStop(network.stationNumber(station.getId())), nameMatcher, merges);
        log.info("  Foreign stops merged into the local station: {}", snapped);
        mergeByOverride(network, merges);
        network.mergeStations(merges.aliasToCanonical());
        log.info("  Deduplication complete: {} total stations merged", merges.aliasToCanonical().size());
    }

    /**
     * Folds each stop that {@code station-overrides.txt} merges into the station it names, which stays canonical; if
     * that one is merged by hand too, into the station at the end of the chain, so the order of the lines is free.
     */
    private static void mergeByOverride(RailNetwork network, StationMerges merges) {
        Map<String, String> byHand = network.appliedOverrides().stream()
                .filter(applied -> "merge".equals(applied.getAction())
                        && network.getStation(applied.getMergedInto()) != null)
                .collect(Collectors.toMap(AppliedStationOverride::getStopId, AppliedStationOverride::getMergedInto,
                        (first, second) -> second));
        for (AppliedStationOverride merge : network.appliedOverrides()) {
            if (!"merge".equals(merge.getAction())) continue;
            Station stop = network.getStation(merge.getStopId());
            Station station = network.getStation(RailNetwork.canonicalOf(merge.getMergedInto(), byHand));
            if (stop == null || station == null) {
                log.warn("  Station override merge {} -> {}: no such station, skipped", merge.getStopId(),
                        merge.getMergedInto());
                continue;
            }
            merges.mergeByHand(stop, station);
        }
    }

    /**
     * Merged stations keep the canonical station's country, so this runs once before any merge, and before the sanity
     * rules, which read it. A station just off the simplified coast prefers its feed's home country, taken from the
     * stations inside a polygon (#264).
     */
    void assignCountries(RailNetwork network) {
        List<Station> stations = List.copyOf(network.stations());
        stations.parallelStream().forEach(station -> station.setCountry(countryLocator
                .countryContaining(station.getLatitude(), station.getLongitude()).orElse(null)));
        Map<String, String> homeBySource = HomeCountries.bySource(stations);
        stations.parallelStream().filter(station -> station.getCountry() == null).forEach(station -> {
            String home = homeBySource.get(StopIds.source(station.getId()));
            station.setCountry(countryLocator.countryAt(station.getLatitude(), station.getLongitude(), home)
                    .orElse(null));
        });
    }

    private static void mergeWithinFeedDuplicates(List<Station> stations, StationMerges merges) {
        Map<String, List<Station>> sameName = stations.parallelStream()
                .filter(station -> station.getName() != null)
                .collect(Collectors.groupingBy(
                        station -> StopIds.source(station.getId()) + "|" + comparableName(station.getName())));
        int merged = mergePairs(sameName.values(), StationDeduplicator::withinOneFeedsStation, merges, "same name");
        log.info("  Within-country duplicates merged: {}", merged);
    }

    /** The name without platform, track or side and without the word for station at its end, for comparing only. */
    private static String comparableName(String name) {
        return STATION_WORD_SUFFIX.matcher(StationMerges.withoutPlatform(name)).replaceFirst("")
                .toLowerCase(Locale.ROOT);
    }

    private static boolean withinOneFeedsStation(StationPair pair) {
        double meters = pair.distanceMeters();
        return meters <= SAME_NAME_MAX_DISTANCE_METERS
                || meters <= PLATFORM_MAX_DISTANCE_METERS && (isPlatform(pair.s1()) || isPlatform(pair.s2()));
    }

    private static boolean isPlatform(Station station) {
        return !StationMerges.withoutPlatform(station.getName()).equals(station.getName().trim());
    }

    private static void mergeSameStationNumbers(List<Station> stations, StationMerges merges) {
        Map<String, List<Station>> byNumber = new HashMap<>();
        for (Station station : stations) {
            Matcher number = STATION_NUMBER.matcher(StopIds.rawId(station.getId()));
            if (number.matches()) byNumber.computeIfAbsent(number.group(1), k -> new ArrayList<>()).add(station);
        }
        int merged = mergePairs(byNumber.values(), pair -> pair.distanceMeters() <= SAME_NUMBER_MAX_DISTANCE_METERS,
                merges, "station number");
        log.info("  Stations merged by station number: {}", merged);
    }

    private void mergeSameStationCodes(List<Station> stations, StationMerges merges) {
        Map<String, List<Station>> byCode = new HashMap<>();
        for (Station station : stations) {
            stationCodes.of(station.getId())
                    .ifPresent(code -> byCode.computeIfAbsent(code, k -> new ArrayList<>()).add(station));
        }
        int merged = mergePairs(byCode.values(),
                pair -> !pair.sameSource() && pair.distanceMeters() <= SAME_CODE_MAX_DISTANCE_METERS, merges,
                "station code");
        log.info("  Cross-border stations merged by station code: {}", merged);
    }

    /** Merges the accepted pairs within each group, the nearest first; returns the number of merges. */
    private static int mergePairs(Collection<List<Station>> groups, Predicate<StationPair> accepted,
                                  StationMerges merges, String reason) {
        List<StationPair> pairs = new ArrayList<>();
        for (List<Station> group : groups) {
            for (int i = 0; i < group.size(); i++) {
                for (int j = i + 1; j < group.size(); j++) pairs.add(StationPair.of(group.get(i), group.get(j)));
            }
        }
        List<StationPair> nearestFirst =
                pairs.parallelStream().filter(accepted).sorted(StationPair.NEAREST_FIRST).toList();
        int merged = 0;
        for (StationPair pair : nearestFirst) {
            if (merges.merge(pair, reason)) merged++;
        }
        return merged;
    }

    /** Pairs of stations of different feeds within the cross-border radius, each pair once, the nearest first. */
    private static List<StationPair> crossBorderCandidates(List<Station> stations) {
        PointGrid<Station> grid = new PointGrid<>(stations, CROSS_BORDER_CELL_SIZE_DEG,
                Station::getLatitude, Station::getLongitude);
        List<StationPair> pairs = new ArrayList<>();
        for (Station s1 : stations) {
            for (Station s2 : grid.near(s1.getLatitude(), s1.getLongitude())) {
                // Each pair from its first station only
                if (s1.getId().compareTo(s2.getId()) >= 0
                        || !isNear(s1.getLatitude(), s1.getLongitude(), s2, CROSS_BORDER_RADIUS_DEG)) {
                    continue;
                }
                StationPair pair = StationPair.of(s1, s2);
                if (!pair.sameSource()) pairs.add(pair);
            }
        }
        pairs.sort(StationPair.NEAREST_FIRST);
        return pairs;
    }

    /**
     * The most similar names first, the nearest of equally similar ones: a stop near two stations of a place would else
     * go into whichever comes first ("Konz Mitte" into "Konz, Bahnhof").
     */
    private static void mergeSimilarNames(List<StationPair> candidates, StationNameMatcher nameMatcher,
                                          StationMerges merges) {
        // The candidates come nearest first, which the stable sort keeps among equally similar ones
        List<SimilarPair> bySimilarity = candidates.parallelStream()
                .map(pair -> new SimilarPair(pair, nameMatcher.similarity(plainName(pair.s1()), plainName(pair.s2()))))
                .sorted(Comparator.comparingDouble(SimilarPair::similarity).reversed())
                .toList();
        int merged = 0;
        for (SimilarPair similar : bySimilarity) {
            StationPair pair = similar.pair();
            Optional<String> reason = sameStationReason(nameMatcher, plainName(pair.s1()),
                    pair.s1().getLatitude(), pair.s1().getLongitude(), pair.s2());
            if (reason.isEmpty() || joinsTwoOfOneFeed(pair, nameMatcher, merges)) continue;
            if (merges.merge(pair, reason.get())) merged++;
        }
        log.info("  Cross-border stations merged by name: {}", merged);
    }

    /**
     * Whether the merge would join stops that one feed lists under different names, through another feed's stop that
     * is like both: the feed tells "Konz" from "Konz Mitte", and the halt "Bělá u Staré Paky zastávka" from the station
     * "Bělá u Staré Paky", so they are two.
     */
    private static boolean joinsTwoOfOneFeed(StationPair pair, StationNameMatcher nameMatcher,
                                             StationMerges merges) {
        List<Station> others = merges.members(merges.stationOf(pair.s2()));
        return merges.members(merges.stationOf(pair.s1())).stream().anyMatch(stop -> others.stream()
                .anyMatch(other -> StationPair.of(stop, other).sameSource()
                        && !nameMatcher.sameStationOfOneFeed(stop.getName(), other.getName())));
    }

    /** Why a stop of another source is this station, by rule 4: near it with a similar name; empty if it is not. */
    static Optional<String> sameStationReason(StationNameMatcher nameMatcher, String name, double latitude,
                                              double longitude, Station station) {
        if (!isNear(latitude, longitude, station, CROSS_BORDER_RADIUS_DEG)) return Optional.empty();
        double similarity = nameMatcher.similarity(name, plainName(station));
        if (similarity >= CROSS_BORDER_MIN_NAME_SIMILARITY) return Optional.of(String.format("sim=%.2f", similarity));
        boolean contained = isNear(latitude, longitude, station, CONTAINED_NAME_RADIUS_DEG)
                && nameMatcher.oneContainsTheOther(name, plainName(station));
        return contained ? Optional.of("name contained") : Optional.empty();
    }

    /** Whichever of its stops an earlier merge kept, and with it a platform in the name or none. */
    private static String plainName(Station station) {
        return station.getName() == null ? null : StationMerges.withoutPlatform(station.getName());
    }

    /** Whether two stops of one source with the same name are near enough to be one station, platforms aside. */
    static boolean withinSameNameDistance(double latitude1, double longitude1, double latitude2, double longitude2) {
        double meters = Coordinates.distanceMeters(latitude1, longitude1, latitude2, longitude2);
        return meters <= SAME_NAME_MAX_DISTANCE_METERS;
    }

    /** Repeats until nothing changes: each merge can make neighbours of a later pair count as one station. */
    private static void mergeSharedTrains(RailNetwork network, SharedTrainMatcher matcher,
                                          List<StationPair> candidates, StationNameMatcher nameMatcher,
                                          StationMerges merges) {
        int merged = 0;
        int roundMerges;
        do {
            roundMerges = 0;
            for (StationPair pair : candidates) {
                if (merges.stationOf(pair.s1()) == merges.stationOf(pair.s2())) continue;
                if (matcher.shareTrains(network.stationNumber(pair.s1().getId()),
                        network.stationNumber(pair.s2().getId()), merges::stationOf)
                        && !joinsTwoOfOneFeed(pair, nameMatcher, merges)
                        && merges.merge(pair, "shared trains")) {
                    roundMerges++;
                }
            }
            merged += roundMerges;
        } while (roundMerges > 0);
        log.info("  Cross-border stations merged by shared trains: {}", merged);
    }

    static boolean isNear(double latitude, double longitude, Station station, double radiusDeg) {
        return Coordinates.areNear(latitude, longitude, station.getLatitude(), station.getLongitude(), radiusDeg);
    }

    private record SimilarPair(StationPair pair, double similarity) {}
}
