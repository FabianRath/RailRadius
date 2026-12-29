package com.railradius.service;

import com.railradius.util.ResourceLines;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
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

    static final StationNameRules APP = new StationNameRules();

    private record Rule(Set<String> sources, Pattern pattern, String replacement) {}

    private final Map<String, List<Rule>> rulesBySource = new HashMap<>();

    StationNameRules() {
        for (String line : ResourceLines.read(RESOURCE)) {
            Rule rule = parse(line);
            rule.sources().forEach(source -> rulesBySource.computeIfAbsent(source, k -> new ArrayList<>()).add(rule));
        }
    }

    /** The name after every rule of the feed in order; the name itself if no two letters in a row are left. */
    String apply(String source, String name) {
        List<Rule> rules = rulesBySource.get(source);
        if (name == null || rules == null) return name;
        String result = name;
        for (Rule rule : rules) {
            result = rule.pattern().matcher(result).replaceFirst(rule.replacement()).strip();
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
