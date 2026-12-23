package com.railradius.service;

import com.railradius.util.ResourceLines;

import java.util.List;
import java.util.regex.Pattern;

/**
 * Turns a feed's train names, numbers, categories and headsigns into what passengers see, by the replacements per
 * feed in {@code train-name-rules.txt}: "0083_FR" is a "FR", "London Waterloo to Woking" goes to its last station.
 */
final class TrainNameRules {

    private static final String RESOURCE = "/train-name-rules.txt";
    private static final int FIELDS = 4;

    private enum Field { NAME, NUMBER, CATEGORY, HEADSIGN }

    private record Rule(String source, Field field, Pattern pattern, String replacement) {}

    private final List<Rule> rules;

    TrainNameRules() {
        rules = ResourceLines.read(RESOURCE).stream().map(TrainNameRules::parse).toList();
    }

    String name(String source, String routeName) {
        return apply(source, Field.NAME, routeName);
    }

    String number(String source, String tripShortName) {
        return apply(source, Field.NUMBER, tripShortName);
    }

    String category(String source, String columnValue) {
        return apply(source, Field.CATEGORY, columnValue);
    }

    String headsign(String source, String tripHeadsign) {
        return apply(source, Field.HEADSIGN, tripHeadsign);
    }

    /** The value after every rule of its field in order; null where nothing is left. */
    private String apply(String source, Field field, String value) {
        if (value == null) return null;
        String result = value;
        for (Rule rule : rules) {
            if (rule.field() != field || !rule.source().equals(source)) continue;
            result = rule.pattern().matcher(result).replaceFirst(rule.replacement());
        }
        return result.isBlank() ? null : result.strip();
    }

    // Format: source;field;pattern;replacement
    private static Rule parse(String line) {
        String[] fields = line.split(";", -1);
        if (fields.length != FIELDS) throw new IllegalStateException("Invalid train name rule: " + line);
        return new Rule(fields[0], Field.valueOf(fields[1].toUpperCase()), Pattern.compile(fields[2]), fields[3]);
    }
}
