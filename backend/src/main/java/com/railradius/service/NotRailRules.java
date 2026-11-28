package com.railradius.service;

import com.railradius.util.ResourceLines;

import java.util.List;
import java.util.Optional;
import java.util.function.Predicate;

/**
 * Trips that feeds publish as rail but that are buses or coaches, from {@code not-rail.txt} (#129): the loader
 * drops them, and a stop only they served is no station. A rule names a whole agency, or a raw stop ID prefix that
 * marks a coach stop (a trip that calls at one is a coach). The {@code ## } heading above a rule is its group.
 */
final class NotRailRules {

    private static final String RULES_RESOURCE = "/not-rail.txt";
    private static final int RULE_FIELDS = 3;

    enum Kind { AGENCY, STOP_PREFIX }

    record Rule(String source, Kind kind, String value, String group) {

        /** The rule as its line has it, for the admin panel. */
        String text() {
            return source + ";" + (kind == Kind.AGENCY ? "agency" : "stop-prefix") + ";" + value;
        }
    }

    private final List<Rule> rules;

    NotRailRules() {
        rules = ResourceLines.readUnderHeadings(RULES_RESOURCE).stream()
                .map(line -> parse(line.line(), line.heading())).toList();
    }

    /** The rule that makes every route of the agency not rail. */
    Optional<Rule> ofAgency(String source, String agencyName) {
        return find(source, Kind.AGENCY, rule -> rule.value.equals(agencyName));
    }

    /** The rule that makes a trip calling at the raw stop not rail. */
    Optional<Rule> ofStop(String source, String rawStopId) {
        return find(source, Kind.STOP_PREFIX, rule -> rawStopId.startsWith(rule.value));
    }

    boolean hasStopRules(String source) {
        return rules.stream().anyMatch(rule -> rule.source.equals(source) && rule.kind == Kind.STOP_PREFIX);
    }

    private Optional<Rule> find(String source, Kind kind, Predicate<Rule> matches) {
        return rules.stream().filter(rule -> rule.source.equals(source) && rule.kind == kind).filter(matches)
                .findFirst();
    }

    // Format: source;agency;agency_name or source;stop-prefix;raw stop ID prefix
    private static Rule parse(String line, String group) {
        String[] fields = line.split(";", RULE_FIELDS);
        if (fields.length != RULE_FIELDS || fields[2].isBlank()) {
            throw new IllegalStateException("Invalid not-rail rule: " + line);
        }
        Kind kind = switch (fields[1].strip()) {
            case "agency" -> Kind.AGENCY;
            case "stop-prefix" -> Kind.STOP_PREFIX;
            default -> throw new IllegalStateException("Invalid not-rail rule: " + line);
        };
        return new Rule(fields[0].strip(), kind, fields[2].strip(), group);
    }
}
