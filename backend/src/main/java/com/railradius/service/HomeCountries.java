package com.railradius.service;

import com.railradius.model.Station;
import com.railradius.util.ResourceLines;
import com.railradius.util.StopIds;

import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.stream.Collectors;

/**
 * A feed's home country is where most of its stations lie; stops abroad are a cross-border train's last stops. For a
 * feed with more of those than stations at home, {@code home-countries.txt} names it.
 */
final class HomeCountries {

    private static final String RESOURCE = "/home-countries.txt";
    private static final double HOME_COUNTRY_MIN_SHARE = 0.5;
    // source -> country
    private static final Map<String, String> BY_RULE = readRules();

    private HomeCountries() {}

    /** Source → its home country, for sources with located stations that have one. */
    static Map<String, String> bySource(Collection<Station> stations) {
        Map<String, Map<String, Long>> countsBySource = stations.stream()
                .filter(station -> station.getCountry() != null)
                .collect(Collectors.groupingBy(station -> StopIds.source(station.getId()),
                        Collectors.groupingBy(Station::getCountry, Collectors.counting())));
        Map<String, String> homeBySource = new HashMap<>();
        countsBySource.forEach((source, counts) ->
                homeOf(source, counts).ifPresent(home -> homeBySource.put(source, home)));
        return homeBySource;
    }

    /** The home country of a feed with stations in these countries, each as often as it has stations there. */
    static Optional<String> of(String source, Collection<String> countries) {
        return homeOf(source,
                countries.stream().collect(Collectors.groupingBy(country -> country, Collectors.counting())));
    }

    private static Optional<String> homeOf(String source, Map<String, Long> counts) {
        return Optional.ofNullable(BY_RULE.get(source)).or(() -> mostOf(counts));
    }

    private static Optional<String> mostOf(Map<String, Long> counts) {
        long total = counts.values().stream().mapToLong(Long::longValue).sum();
        return counts.entrySet().stream()
                .max(Map.Entry.comparingByValue())
                .filter(top -> top.getValue() > total * HOME_COUNTRY_MIN_SHARE)
                .map(Map.Entry::getKey);
    }

    private static Map<String, String> readRules() {
        Map<String, String> rules = new HashMap<>();
        for (String line : ResourceLines.read(RESOURCE)) {
            List<String> fields = ResourceLines.fields(line);
            if (fields.size() != 2 || rules.put(fields.get(0), fields.get(1)) != null) {
                throw new IllegalStateException("Bad or repeated line in home-countries.txt: " + line);
            }
        }
        return Map.copyOf(rules);
    }
}
