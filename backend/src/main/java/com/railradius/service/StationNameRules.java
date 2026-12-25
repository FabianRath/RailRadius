package com.railradius.service;

import com.railradius.util.ResourceLines;

import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Takes what a feed adds to its station names out of them, by the replacements per feed in
 * {@code station-name-rules.txt}: "S Südkreuz Bhf (Berlin)" is "Berlin Südkreuz", "Roskilde St." is "Roskilde".
 */
final class StationNameRules {

    private static final String RESOURCE = "/station-name-rules.txt";
    private static final int FIELDS = 3;
    private static final Pattern LETTERS = Pattern.compile("\\p{L}{2}");

    private record Rule(Set<String> sources, Pattern pattern, String replacement) {}

    private final List<Rule> rules;

    StationNameRules() {
        rules = ResourceLines.read(RESOURCE).stream().map(StationNameRules::parse).toList();
    }

    /** The name after every rule of the feed in order; the name itself if none has letters left. */
    String apply(String source, String name) {
        if (name == null) return null;
        String result = name;
        for (Rule rule : rules) {
            if (rule.sources().contains(source)) {
                result = rule.pattern().matcher(result).replaceFirst(rule.replacement()).strip();
            }
        }
        return LETTERS.matcher(result).find() ? result : name;
    }

    // Format: source[,source...];pattern;replacement
    private static Rule parse(String line) {
        String[] fields = line.split(";", -1);
        if (fields.length != FIELDS) throw new IllegalStateException("Invalid station name rule: " + line);
        return new Rule(Set.of(fields[0].split(",")), Pattern.compile(fields[1]), fields[2]);
    }
}
