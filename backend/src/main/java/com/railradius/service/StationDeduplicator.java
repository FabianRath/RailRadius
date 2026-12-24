package com.railradius.service;

import com.railradius.dto.AppliedStationOverride;
import com.railradius.model.Station;
import com.railradius.util.Coordinates;
import com.railradius.util.StopIds;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * Merges stations that are the same place after all feeds are loaded. The rules run in this order, each on the
 * stations the earlier ones left:
 * <ol>
 *   <li>exact-name duplicates within one feed, also where a feed lists a station's platforms as stops of their own:
 *       "Adelaide (Platform 1)" and "Adelaide (Platform 2)" become one "Adelaide";</li>
 *   <li>stations of different feeds with the same station code ({@link StationCodes}) up to a few km apart, as one
 *       feed's coordinates can be that far off;</li>
 *   <li>stations of different feeds near each other with similar names ({@link StationNameMatcher}), or very near
 *       each other where one name has all the other's words;</li>
 *   <li>stations of different feeds near each other that share trains ({@link SharedTrainMatcher}): needs rules 2
 *       and 3 first, as it compares neighbouring stations;</li>
 *   <li>a feed's stops abroad folded into the local feed's station ({@link ForeignStopSnapper}).</li>
 * </ol>
 * In rules 1 to 4 the better connected station survives; in rule 5 the local one. Last, the {@code merge} lines of
 * {@code station-overrides.txt} fold a stop into the station they name, which survives whatever the rules decided.
 */
@Component
@Slf4j
@RequiredArgsConstructor
public class StationDeduplicator {

    // ~200 m
    private static final double WITHIN_FEED_RADIUS_DEG = 0.002;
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
    // A platform listed as a stop of its own, without a parent station (#77)
    private static final Pattern PLATFORM_SUFFIX =
            Pattern.compile("\\s*\\(platform\\b[^)]*\\)\\s*$", Pattern.CASE_INSENSITIVE);

    private static final StationNameMatcher NAME_MATCHER = new StationNameMatcher();

    private final CountryLocator countryLocator;
    private final StationCodes stationCodes = new StationCodes();

    void deduplicate(RailNetwork network) {
        log.info("=== Station deduplication ===");
        assignCountries(network);
        UtcStations.giveLocalZones(network.stations());
        Map<String, String> aliasToCanonical = findWithinFeedDuplicates(network);
        mergeSameStationCodes(network, aliasToCanonical);
        List<StationPair> candidates = crossBorderCandidates(network);
        mergeSimilarNames(network, candidates, aliasToCanonical);
        mergeSharedTrains(network, candidates, aliasToCanonical);
        int snapped = ForeignStopSnapper.snap(network.stations(), NAME_MATCHER, aliasToCanonical);
        log.info("  Foreign stops merged into the local station: {}", snapped);
        mergeByOverride(network, aliasToCanonical);
        if (!aliasToCanonical.isEmpty()) network.mergeStations(aliasToCanonical);
        log.info("  Deduplication complete: {} total stations merged", aliasToCanonical.size());
    }

    /**
     * Folds each stop that {@code station-overrides.txt} merges into the station it names. That station stays
     * canonical: a rule that merged it into another station, perhaps the stop itself, is undone.
     */
    private static void mergeByOverride(RailNetwork network, Map<String, String> aliasToCanonical) {
        for (AppliedStationOverride merge : network.appliedOverrides()) {
            if (!"merge".equals(merge.getAction())) continue;
            if (network.getStation(merge.getStopId()) == null || network.getStation(merge.getMergedInto()) == null) {
                log.warn("  Station override merge {} -> {}: no such station, skipped", merge.getStopId(),
                        merge.getMergedInto());
                continue;
            }
            aliasToCanonical.remove(merge.getMergedInto());
            aliasToCanonical.put(merge.getStopId(), merge.getMergedInto());
        }
    }

    /**
     * Merged stations keep the canonical station's country, so this runs once before any merge. A station just off
     * the simplified coast prefers its feed's home country, taken from the stations inside a polygon (#264).
     */
    private void assignCountries(RailNetwork network) {
        for (Station station : network.stations()) {
            station.setCountry(countryLocator.countryContaining(station.getLatitude(), station.getLongitude())
                    .orElse(null));
        }
        Map<String, String> homeBySource = HomeCountries.bySource(network.stations());
        for (Station station : network.stations()) {
            if (station.getCountry() != null) continue;
            String home = homeBySource.get(StopIds.source(station.getId()));
            station.setCountry(countryLocator.countryAt(station.getLatitude(), station.getLongitude(), home)
                    .orElse(null));
        }
    }

    private Map<String, String> findWithinFeedDuplicates(RailNetwork network) {
        Map<String, List<Station>> byName = new HashMap<>();
        for (Station station : network.stations()) {
            if (station.getName() != null) {
                byName.computeIfAbsent(withoutPlatform(station.getName()), k -> new ArrayList<>()).add(station);
            }
        }

        Map<String, String> aliasToCanonical = new HashMap<>();
        for (List<Station> sameName : byName.values()) {
            if (sameName.size() < 2) continue;
            Map<String, List<Station>> bySource = sameName.stream()
                    .collect(Collectors.groupingBy(s -> StopIds.source(s.getId())));
            for (List<Station> group : bySource.values()) {
                mergeNearbyPairs(network, group, aliasToCanonical);
            }
        }
        log.info("  Within-country duplicates merged: {}", aliasToCanonical.size());
        return aliasToCanonical;
    }

    private void mergeNearbyPairs(RailNetwork network, List<Station> group, Map<String, String> aliasToCanonical) {
        for (int i = 0; i < group.size(); i++) {
            for (int j = i + 1; j < group.size(); j++) {
                Station s1 = group.get(i);
                Station s2 = group.get(j);
                if (aliasToCanonical.containsKey(s1.getId()) || aliasToCanonical.containsKey(s2.getId())) continue;
                if (!areNear(s1, s2, WITHIN_FEED_RADIUS_DEG)) continue;
                Station canonical = betterConnected(network, s1, s2);
                aliasToCanonical.put((canonical == s1 ? s2 : s1).getId(), canonical.getId());
                canonical.setName(withoutPlatform(canonical.getName()));
            }
        }
    }

    private static String withoutPlatform(String name) {
        return PLATFORM_SUFFIX.matcher(name).replaceFirst("").trim();
    }

    private void mergeSameStationCodes(RailNetwork network, Map<String, String> aliasToCanonical) {
        Map<String, List<Station>> byCode = new HashMap<>();
        for (Station station : network.stations()) {
            if (aliasToCanonical.containsKey(station.getId())) continue;
            stationCodes.of(station.getId())
                    .ifPresent(code -> byCode.computeIfAbsent(code, k -> new ArrayList<>()).add(station));
        }
        int merges = 0;
        for (Map.Entry<String, List<Station>> sameCode : byCode.entrySet()) {
            merges += mergeSameCodePairs(network, sameCode.getKey(), sameCode.getValue(), aliasToCanonical);
        }
        log.info("  Cross-border stations merged by station code: {}", merges);
    }

    /** Returns the number of merges. */
    private static int mergeSameCodePairs(RailNetwork network, String code, List<Station> sameCode,
                                          Map<String, String> aliasToCanonical) {
        int merges = 0;
        for (int i = 0; i < sameCode.size(); i++) {
            for (int j = i + 1; j < sameCode.size(); j++) {
                StationPair pair = new StationPair(sameCode.get(i), sameCode.get(j));
                if (pair.eitherMerged(aliasToCanonical) || pair.sameSource()) continue;
                if (pair.distanceMeters() > SAME_CODE_MAX_DISTANCE_METERS) continue;
                mergeIntoBetterConnected(network, pair, aliasToCanonical, "station code " + code);
                merges++;
            }
        }
        return merges;
    }

    /** Pairs of stations of different feeds within the cross-border radius, each pair once. */
    private static List<StationPair> crossBorderCandidates(RailNetwork network) {
        PointGrid<Station> grid = new PointGrid<>(network.stations(), CROSS_BORDER_CELL_SIZE_DEG,
                Station::getLatitude, Station::getLongitude);
        List<StationPair> pairs = new ArrayList<>();
        for (Station s1 : network.stations()) {
            for (Station s2 : grid.near(s1.getLatitude(), s1.getLongitude())) {
                if (s1.getId().compareTo(s2.getId()) >= 0) continue;
                if (StopIds.source(s1.getId()).equals(StopIds.source(s2.getId()))) continue;
                if (areNear(s1, s2, CROSS_BORDER_RADIUS_DEG)) pairs.add(new StationPair(s1, s2));
            }
        }
        return pairs;
    }

    private static void mergeSimilarNames(RailNetwork network, List<StationPair> candidates,
                                  Map<String, String> aliasToCanonical) {
        int merges = 0;
        for (StationPair pair : candidates) {
            if (pair.eitherMerged(aliasToCanonical)) continue;
            Optional<String> reason = sameStationReason(pair.s1().getName(), pair.s1().getLatitude(),
                    pair.s1().getLongitude(), pair.s2());
            if (reason.isEmpty()) continue;
            mergeIntoBetterConnected(network, pair, aliasToCanonical, reason.get());
            merges++;
        }
        log.info("  Cross-border stations merged by name: {}", merges);
    }

    /** Why a stop of another source is this station, by rule 3: near it with a similar name; empty if it is not. */
    static Optional<String> sameStationReason(String name, double latitude, double longitude, Station station) {
        if (!isNear(latitude, longitude, station, CROSS_BORDER_RADIUS_DEG)) return Optional.empty();
        double similarity = NAME_MATCHER.similarity(name, station.getName());
        if (similarity >= CROSS_BORDER_MIN_NAME_SIMILARITY) return Optional.of(String.format("sim=%.2f", similarity));
        boolean contained = isNear(latitude, longitude, station, CONTAINED_NAME_RADIUS_DEG)
                && NAME_MATCHER.oneContainsTheOther(name, station.getName());
        return contained ? Optional.of("name contained") : Optional.empty();
    }

    /** Whether two stops of one source with the same name are near enough to be one station, as rule 1 has it. */
    static boolean withinOneFeedsStation(double latitude1, double longitude1, double latitude2, double longitude2) {
        return Coordinates.areNear(latitude1, longitude1, latitude2, longitude2, WITHIN_FEED_RADIUS_DEG);
    }

    /** Repeats until nothing changes: each merge can make neighbours of a later pair count as one station. */
    private void mergeSharedTrains(RailNetwork network, List<StationPair> candidates,
                                  Map<String, String> aliasToCanonical) {
        int merges = 0;
        int roundMerges;
        do {
            roundMerges = 0;
            for (StationPair pair : candidates) {
                if (pair.eitherMerged(aliasToCanonical)) continue;
                if (!SharedTrainMatcher.shareTrains(network, pair.s1().getId(), pair.s2().getId(),
                        aliasToCanonical)) {
                    continue;
                }
                mergeIntoBetterConnected(network, pair, aliasToCanonical, "shared trains");
                roundMerges++;
            }
            merges += roundMerges;
        } while (roundMerges > 0);
        log.info("  Cross-border stations merged by shared trains: {}", merges);
    }

    private static void mergeIntoBetterConnected(RailNetwork network, StationPair pair,
                                                 Map<String, String> aliasToCanonical, String reason) {
        Station canonical = betterConnected(network, pair.s1(), pair.s2());
        Station alias = canonical == pair.s1() ? pair.s2() : pair.s1();
        aliasToCanonical.put(alias.getId(), canonical.getId());
        log.info("  MERGED: '{}' ({}) -> '{}' ({}) [{}]",
                alias.getId(), alias.getName(), canonical.getId(), canonical.getName(), reason);
    }

    /** The station with more outgoing edges; s1 on a tie. */
    private static Station betterConnected(RailNetwork network, Station s1, Station s2) {
        return network.getNeighbors(s1.getId()).size() >= network.getNeighbors(s2.getId()).size() ? s1 : s2;
    }

    private static boolean areNear(Station s1, Station s2, double radiusDeg) {
        return isNear(s1.getLatitude(), s1.getLongitude(), s2, radiusDeg);
    }

    private static boolean isNear(double latitude, double longitude, Station station, double radiusDeg) {
        return Coordinates.areNear(latitude, longitude, station.getLatitude(), station.getLongitude(), radiusDeg);
    }

    private record StationPair(Station s1, Station s2) {

        boolean eitherMerged(Map<String, String> aliasToCanonical) {
            return aliasToCanonical.containsKey(s1.getId()) || aliasToCanonical.containsKey(s2.getId());
        }

        boolean sameSource() {
            return StopIds.source(s1.getId()).equals(StopIds.source(s2.getId()));
        }

        double distanceMeters() {
            return Coordinates.distanceMeters(s1.getLatitude(), s1.getLongitude(), s2.getLatitude(), s2.getLongitude());
        }
    }
}
