package com.railradius.service;

import com.railradius.util.ResourceLines;

import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * The feeds whose train numbers join the parts of a cut train ({@link ThroughTrains}), from
 * {@code train-number-feeds.txt}, and the countries where a number inside one line needs the feed's block too.
 */
final class TrainNumberFeeds {

    private static final String RESOURCE = "/train-number-feeds.txt";
    private static final String SEPARATOR = ";";

    // source -> the country where its lines need a block, empty for none
    private final Map<String, String> blockCountryBySource = new HashMap<>();
    private final Set<String> blockCountries;

    TrainNumberFeeds() {
        for (String line : ResourceLines.read(RESOURCE)) {
            String[] fields = line.split(SEPARATOR, -1);
            if (fields.length > 2) throw new IllegalStateException("Bad line in train-number-feeds.txt: " + line);
            String country = fields.length == 2 ? fields[1].strip() : "";
            if (blockCountryBySource.put(fields[0].strip(), country) != null) {
                throw new IllegalStateException("Feed listed twice in train-number-feeds.txt: " + line);
            }
        }
        blockCountries = blockCountryBySource.values().stream().filter(country -> !country.isEmpty())
                .collect(Collectors.toUnmodifiableSet());
    }

    boolean contains(String source) {
        return blockCountryBySource.containsKey(source);
    }

    /** Whether the blocks of the feed's trips are needed to join them. */
    boolean needsBlocks(String source) {
        return !blockCountryBySource.getOrDefault(source, "").isEmpty();
    }

    /** Whether parts of one line in the country (null if unknown) are joined by number only with one block. */
    boolean needsBlockIn(String country) {
        return country != null && blockCountries.contains(country);
    }
}
