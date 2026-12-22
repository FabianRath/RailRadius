package com.railradius.service;

import com.railradius.util.ResourceLines;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** The {@link DataQuality} of each feed, from {@code feed-quality.txt}; a feed not listed is {@link DataQuality#EXACT}. */
final class FeedQualities {

    private static final String RESOURCE = "/feed-quality.txt";
    private static final String SEPARATOR = ";";

    private final Map<String, DataQuality> bySource;

    FeedQualities() {
        this(ResourceLines.read(RESOURCE));
    }

    FeedQualities(List<String> lines) {
        Map<String, DataQuality> qualities = new HashMap<>();
        for (String line : lines) {
            String[] fields = line.split(SEPARATOR, -1);
            if (fields.length != 2) throw new IllegalStateException("Bad line in feed-quality.txt: " + line);
            if (qualities.put(fields[0].strip(), DataQuality.parse(fields[1])) != null) {
                throw new IllegalStateException("Feed listed twice in feed-quality.txt: " + line);
            }
        }
        bySource = Map.copyOf(qualities);
    }

    DataQuality of(String source) {
        return bySource.getOrDefault(source, DataQuality.EXACT);
    }
}
