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
import java.util.Map;
import java.util.regex.MatchResult;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * The names stations are shown with, chosen once all merges are done, so they never decide one. Of the feeds that
 * share a station the one of its country names it ("Antwerpen-Centraal" by the Belgian feed), as a feed writes stops
 * abroad in its own way; then the feed's additions go ({@link StationNameRules}).
 */
@Component
@Slf4j
class StationDisplayNames {

    // Two stations this near with one name could not be told apart
    private static final double SAME_NAME_RADIUS_DEG = 0.2;
    // A dot stays with its word, as it marks a shortened one
    private static final Pattern WORD = Pattern.compile("[\\p{L}\\p{N}]+\\.?");

    private final StationNameRules rules = new StationNameRules();

    /** Station ID → the name to show, for the stations whose own name is another one. */
    Map<String, String> of(RailNetwork network) {
        Collection<Station> stations = network.stations();
        Map<String, String> homeBySource = HomeCountries.bySource(stations.stream()
                .flatMap(station -> withMerged(network, station)).toList());
        Map<String, String> shown = new HashMap<>();
        for (Station station : stations) {
            if (station.getName() == null) continue;
            shown.put(station.getId(), displayName(network, station, homeBySource));
        }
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
        String home = withMerged(network, station).filter(stop -> isAtHome(stop, station, homeBySource))
                .map(this::cleaned).findFirst().orElse(own);
        // "Schaidt (Pfalz)" abroad says more than "Schaidt" at home; accents a feed abroad leaves out are missed
        boolean ownSaysAll = saysAllOf(own, home) && (hasAccents(own) || !hasAccents(home));
        return ownSaysAll ? own : home;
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

    /** Whether the name has the other one's words in order, a shortened one ("S.", "n.") as the start of a longer. */
    private static boolean saysAllOf(String name, String other) {
        List<String> otherWords = words(other);
        int next = 0;
        for (String word : words(name)) {
            if (next < otherWords.size() && isWordOf(otherWords.get(next), word)) next++;
        }
        return next == otherWords.size();
    }

    private static boolean isWordOf(String word, String longer) {
        if (word.equals(longer)) return true;
        return word.endsWith(".") && longer.startsWith(word.substring(0, word.length() - 1));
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
