package com.railradius.service;

import com.railradius.model.Station;
import com.railradius.util.StopIds;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.MatchResult;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * The names stations are shown with, chosen once all merges are done, so they never decide one: the station's own
 * without its feed's additions ({@link StationNameRules}). Where a feed of the station's country has the same name with
 * the town or with accents, its name is shown, as a feed writes stops abroad in its own way. Where the name is nothing
 * but the word for a station, any feed's with the town is ("Stuttgart Hauptbahnhof").
 */
@Component
@Slf4j
class StationDisplayNames {

    // Two stations this near with one name could not be told apart
    private static final double SAME_NAME_RADIUS_DEG = 0.2;
    private static final Pattern STATION_WORD =
            Pattern.compile("(?:(?:haupt|nord|sud|ost|west)?bahnhof|hbf)(?: \\(?tief\\)?)?");
    private static final Pattern WORD = Pattern.compile("[\\p{L}\\p{N}]+");

    private final StationNameRules rules = new StationNameRules();

    /** Station ID → the name to show, for those of the stations whose own name is another one. */
    Map<String, String> of(RailNetwork network, List<Station> stations) {
        Map<String, String> homeBySource = HomeCountries.bySource(stations.stream()
                .flatMap(station -> withMerged(network, station)).toList());
        Map<String, String> shown = stations.parallelStream().filter(station -> station.getName() != null)
                .collect(Collectors.toConcurrentMap(Station::getId,
                        station -> displayName(network, station, homeBySource)));
        keepApart(stations, shown);
        Map<String, String> changed = new HashMap<>();
        for (Station station : stations) {
            String name = shown.get(station.getId());
            if (name != null && !name.equals(station.getName())) changed.put(station.getId(), name);
        }
        log.info("Station display names: {} of {} differ from the feed's", changed.size(), stations.size());
        return changed;
    }

    private String displayName(RailNetwork network, Station station, Map<String, String> homeBySource) {
        String own = cleaned(station);
        boolean anyFeed = isOnlyAStationWord(own);
        return withMerged(network, station)
                .filter(stop -> stop.getName() != null && (anyFeed || isAtHome(stop, station, homeBySource)))
                .map(this::cleaned).filter(home -> isFuller(home, own)).findFirst().orElse(own);
    }

    /** Whether a name says no place, as Stuttgart's in the German feed: "Hauptbahnhof". */
    static boolean isOnlyAStationWord(String name) {
        return STATION_WORD.matcher(StationNameVariants.fold(name)).matches();
    }

    /**
     * Whether a name is the other one with the town before it ("Malmö Triangeln", "Triangeln") or with the accents it
     * leaves out ("Chałupki", "Chalupki"), so nothing of the other is lost: not another language's ("Anvers-Central"
     * for "Antwerpen-Centraal"), and not one in capitals.
     */
    private static boolean isFuller(String name, String other) {
        List<String> words = words(name);
        List<String> otherWords = words(other);
        int extraWords = words.size() - otherWords.size();
        if (extraWords < 0 || !words.subList(extraWords, words.size()).equals(otherWords)) return false;
        if (name.equals(name.toUpperCase(Locale.ROOT)) && !other.equals(other.toUpperCase(Locale.ROOT))) return false;
        return extraWords > 0 ? hasAccents(name) || !hasAccents(other) : hasAccents(name) && !hasAccents(other);
    }

    private String cleaned(Station stop) {
        return rules.apply(StopIds.source(stop.getId()), stop.getName());
    }

    /** Whether the stop is of a feed at home in the station's country. */
    private static boolean isAtHome(Station stop, Station station, Map<String, String> homeBySource) {
        return stop.getName() != null && station.getCountry() != null
                && station.getCountry().equals(homeBySource.get(StopIds.source(stop.getId())));
    }

    /** The station, then the stops merged into it by ID. */
    private static Stream<Station> withMerged(RailNetwork network, Station station) {
        return Stream.concat(Stream.of(station),
                network.mergedStations(station.getId()).stream().sorted(Comparator.comparing(Station::getId)));
    }

    private static List<String> words(String name) {
        return WORD.matcher(StationNameVariants.fold(name)).results().map(MatchResult::group).toList();
    }

    private static boolean hasAccents(String name) {
        return name.chars().anyMatch(c -> c > 0x7f && Character.isLetter(c));
    }

    /** Gives stations near each other their feeds' names back where only the shown ones are the same. */
    private static void keepApart(Collection<Station> stations, Map<String, String> shown) {
        Map<String, List<Station>> byName = new HashMap<>();
        for (Station station : stations) {
            String name = shown.get(station.getId());
            if (name == null || station.getLatitude() == null || station.getLongitude() == null) continue;
            byName.computeIfAbsent(name, k -> new ArrayList<>()).add(station);
        }
        for (List<Station> sameName : byName.values()) {
            for (Station station : sameName) {
                boolean ambiguous = sameName.stream().anyMatch(other -> !other.getName().equals(station.getName())
                        && StationDeduplicator.isNear(station.getLatitude(), station.getLongitude(), other,
                                SAME_NAME_RADIUS_DEG));
                if (ambiguous) shown.put(station.getId(), station.getName());
            }
        }
    }
}
