package com.railradius.service;

import com.railradius.util.ResourceLines;

import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * Turns a feed's train names, numbers, categories, headsigns and operators into what passengers see, by the
 * replacements per feed in {@code train-name-rules.txt}: "0083_FR" is a "FR", "London Waterloo to Woking" goes to its
 * last station.
 */
final class TrainNameRules {

    private static final String RESOURCE = "/train-name-rules.txt";
    private static final int FIELDS = 4;

    private enum Field { NAME, NUMBER, CATEGORY, HEADSIGN, OPERATOR, DIRECTION }

    private record Target(String source, Field field) {}

    private record Rule(Target target, Pattern pattern, String replacement) {}

    private final Map<Target, List<Rule>> rules;

    TrainNameRules() {
        rules = ResourceLines.read(RESOURCE).stream().map(TrainNameRules::parse)
                .collect(Collectors.groupingBy(Rule::target));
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

    String operator(String source, String agencyName) {
        return apply(source, Field.OPERATOR, agencyName);
    }

    /** Where a route's trains go by its name; null for a feed whose route names don't say. */
    String direction(String source, String routeName) {
        boolean said = rules.containsKey(new Target(source, Field.DIRECTION));
        return said ? apply(source, Field.DIRECTION, routeName) : null;
    }

    /** The value after every rule of its field in order; null where nothing is left. */
    private String apply(String source, Field field, String value) {
        if (value == null) return null;
        String result = value;
        for (Rule rule : rules.getOrDefault(new Target(source, field), List.of())) {
            result = rule.pattern().matcher(result).replaceFirst(rule.replacement());
        }
        return result.isBlank() ? null : result.strip();
    }

    // Format: source;field;pattern;replacement
    private static Rule parse(String line) {
        String[] fields = line.split(";", -1);
        if (fields.length != FIELDS) throw new IllegalStateException("Invalid train name rule: " + line);
        Field field = Field.valueOf(fields[1].toUpperCase(Locale.ROOT));
        return new Rule(new Target(fields[0], field), Pattern.compile(fields[2]), fields[3]);
    }
}
