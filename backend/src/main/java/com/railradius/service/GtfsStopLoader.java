package com.railradius.service;

import com.railradius.dto.AppliedStationOverride;
import com.railradius.model.Station;
import com.railradius.util.Coordinates;
import com.railradius.util.StopIds;
import lombok.extern.slf4j.Slf4j;

import java.io.IOException;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import java.util.zip.ZipFile;

/** Loads and canonicalises a feed's stops, names and station overrides. */
@Slf4j
public class GtfsStopLoader {

    // ~150 m: same-name stops of one feed closer than this are one station
    private static final double SAME_NAME_STOP_RADIUS_DEG = 0.0015;

    private static final List<Pattern> ARRIVAL_DEPARTURE_PATTERNS = Stream.of(
                    "_ARRIVAL$", "_DEPARTURE$", "_ARR$", "_DEP$", "^ARRIVAL_", "^DEPARTURE_", "^ARR_", "^DEP_")
            .map(regex -> Pattern.compile(regex, Pattern.CASE_INSENSITIVE))
            .toList();

    private final StationOverrides overrides = new StationOverrides();

    /** timeZone is stop_timezone, or the right one where an override says it is wrong: then the feed's is wrongZone. */
    record GtfsStop(String stopId, String name, double lat, double lon, String parentStation, String timeZone,
                    String wrongZone, String vehicleType) {

        /** Seconds to add to the feed's times at the stop, which it worked out on that day with the wrong clock. */
        int clockErrorSeconds(int epochDay) {
            return wrongZone == null ? 0 : FeedClock.secondsAhead(wrongZone, timeZone, epochDay);
        }
    }

    Map<String, GtfsStop> load(ZipFile zipFile) throws IOException {
        Map<String, GtfsStop> stops = new HashMap<>();
        GtfsCsvReader.SharedTexts parents = new GtfsCsvReader.SharedTexts();
        GtfsCsvReader.SharedTexts timeZones = new GtfsCsvReader.SharedTexts();
        GtfsCsvReader.SharedTexts vehicleTypes = new GtfsCsvReader.SharedTexts();
        try (GtfsCsvReader csv = GtfsCsvReader.open(zipFile, "stops.txt")) {
            int idCol = csv.column("stop_id");
            int nameCol = csv.column("stop_name");
            int latCol = csv.column("stop_lat");
            int lonCol = csv.column("stop_lon");
            int parentCol = csv.column("parent_station");
            int timeZoneCol = csv.column("stop_timezone");
            int vehicleTypeCol = csv.column("vehicle_type");
            while (csv.next()) {
                String stopId = csv.text(idCol);
                if (stopId == null) continue;
                stops.put(stopId, new GtfsStop(stopId, csv.text(nameCol), csv.decimal(latCol),
                        csv.decimal(lonCol), csv.sharedText(parentCol, parents),
                        csv.sharedText(timeZoneCol, timeZones), null,
                        csv.sharedText(vehicleTypeCol, vehicleTypes)));
            }
        }
        return stops;
    }

    void splitTwoLanguageNames(Map<String, GtfsStop> stops, String source, TwoLanguageNames twoLanguageNames,
                               StopNameTranslations translations) {
        stops.replaceAll((stopId, stop) -> twoLanguageNames.stopName(source, stop.name())
                .map(name -> {
                    if (name.english() != null) translations.addEnglish(stopId, name.english());
                    return new GtfsStop(stopId, name.local(), stop.lat(), stop.lon(), stop.parentStation(),
                            stop.timeZone(), stop.wrongZone(), stop.vehicleType());
                })
                .orElse(stop));
    }

    Set<String> applyOverrides(Map<String, GtfsStop> stops, String source, StopNameTranslations translations,
                               List<AppliedStationOverride> applied) {
        Set<String> hidden = new HashSet<>();
        for (GtfsStop stop : List.copyOf(stops.values())) {
            overrides.of(source, stop.stopId()).ifPresent(override -> {
                if (override.action() == StationOverrides.Action.HIDE) {
                    hidden.add(stop.stopId());
                } else if (override.action() == StationOverrides.Action.MOVE) {
                    stops.put(stop.stopId(), new GtfsStop(stop.stopId(), stop.name(), override.lat(), override.lon(),
                            stop.parentStation(), stop.timeZone(), null, stop.vehicleType()));
                } else if (override.action() == StationOverrides.Action.CLOCK) {
                    stops.put(stop.stopId(), new GtfsStop(stop.stopId(), stop.name(), stop.lat(), stop.lon(),
                            stop.parentStation(), override.timeZone(), stop.timeZone(), stop.vehicleType()));
                } else if (override.action() == StationOverrides.Action.ENGLISH) {
                    translations.correctEnglish(stop.stopId(), override.english());
                    stops.values().stream().filter(child -> stop.stopId().equals(child.parentStation()))
                            .forEach(child -> translations.correctEnglish(child.stopId(), override.english()));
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

    private static AppliedStationOverride applied(GtfsStop stop, String source,
                                                  StationOverrides.Fix override) {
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

    Collection<StationOverrides.Fix> stationOverrides() {
        return overrides.all();
    }

    static boolean hasCoordinates(GtfsStop stop) {
        return stop.lat() != 0.0 || stop.lon() != 0.0;
    }

    /**
     * Fills {@code stations} with the stations of the stops in {@code calledAt}; returns the station ID of every stop
     * of those stations, also of one that no trip calls at, whose names are the station's too.
     */
    Map<String, String> buildStations(Map<String, GtfsStop> stops, Stream<String> calledAt, String source,
                                      FeedClock clock, StationNameCasing casing, StopNameTranslations translations,
                                      Map<String, Station> stations) {
        String feedZone = clock == FeedClock.REFERENCE ? null : clock.zone().getId();
        Map<String, GtfsStop> validStops = new LinkedHashMap<>();
        for (GtfsStop stop : stops.values()) {
            if (hasCoordinates(stop)) validStops.put(stop.stopId(), stop);
        }
        Map<String, String> rawToRepresentative = mergeStops(validStops);
        Map<String, String> canonicalByRaw = HashMap.newHashMap(validStops.size());
        rawToRepresentative.forEach((rawId, representativeId) ->
                canonicalByRaw.put(rawId, canonicaliseStopId(representativeId, source)));
        Set<String> used = calledAt.map(canonicalByRaw::get).collect(Collectors.toSet());
        Map<String, String> rawToCanonical = new HashMap<>();
        for (GtfsStop stop : validStops.values()) {
            String canonical = canonicalByRaw.get(stop.stopId());
            if (!used.contains(canonical)) continue;
            GtfsStop representative = validStops.get(rawToRepresentative.get(stop.stopId()));
            Station station = stations.computeIfAbsent(canonical, id ->
                    Station.builder()
                            .id(id)
                            .name(representative.name() != null
                                    ? casing.apply(translations.displayName(
                                            representative.stopId(), representative.name()))
                                    : id)
                            .latitude(representative.lat())
                            .longitude(representative.lon())
                            .parentStation(representative.parentStation() != null
                                    ? canonicaliseStopId(representative.parentStation(), source) : null)
                            .timeZone(representative.timeZone() == null ? feedZone
                                    : FeedClock.zoneOf(representative.timeZone()).map(ZoneId::getId).orElse(feedZone))
                            .build());
            rawToCanonical.put(stop.stopId(), station.getId());
        }
        log.info("  Stops: {} valid, {} unique after dedup, {} skipped (no coords)",
                validStops.size(), rawToRepresentative.values().stream().distinct().count(),
                stops.size() - validStops.size());
        return rawToCanonical;
    }

    /** The ID of the stop that stands for each stop's station: its parent's, else the one of its name group. */
    private Map<String, String> mergeStops(Map<String, GtfsStop> validStops) {
        Map<String, String> topLevelToRepresentative = mergeSameNameStops(validStops);
        Map<String, String> rawToRepresentative = new HashMap<>();
        for (GtfsStop stop : validStops.values()) {
            String topLevelId = hasParent(stop, validStops) ? stop.parentStation() : stop.stopId();
            rawToRepresentative.put(stop.stopId(),
                    topLevelToRepresentative.getOrDefault(topLevelId, topLevelId));
        }
        return rawToRepresentative;
    }

    private static boolean hasParent(GtfsStop stop, Map<String, GtfsStop> validStops) {
        return stop.parentStation() != null && validStops.containsKey(stop.parentStation());
    }

    /** Of the stops without a parent. */
    private Map<String, String> mergeSameNameStops(Map<String, GtfsStop> validStops) {
        Map<String, List<GtfsStop>> byName = new HashMap<>();
        for (GtfsStop stop : validStops.values()) {
            if (stop.name() == null || hasParent(stop, validStops)) continue;
            byName.computeIfAbsent(stop.name().trim(), k -> new ArrayList<>()).add(stop);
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

    static Map<String, Set<String>> translatedNames(StopNameTranslations translations,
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
        if (!translatedNames.isEmpty()) log.info("  Translated names: {} stations", translatedNames.size());
        return translatedNames;
    }

    static String canonicaliseStopId(String rawId, String source) {
        String id = rawId.trim();
        // Every pattern has one, and hardly any of a feed's stops
        boolean changed = id.indexOf('_') >= 0;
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
