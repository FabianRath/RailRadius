package com.railradius.service;

import com.railradius.service.GtfsStopLoader.GtfsStop;
import com.railradius.service.RailTripReader.RailRoute;
import com.railradius.util.ResourceLines;

import java.util.Arrays;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Trips that feeds publish as rail but that are buses, coaches or metros, from {@code not-rail.txt} (#129): the loader
 * drops them, and a stop only they served is no station. A rule names a whole agency, a route by its name (such as
 * the replacement buses a feed files under its train type, #244), a raw stop ID prefix or a {@code vehicle_type} of
 * stops.txt that marks a coach stop (a trip that calls at one is a coach), or a raw stop ID that is no rail station
 * though rail trips call at it, such as a metro station that through trains run across: trips are cut there and keep
 * their parts on either side; or two raw stop IDs, joined by {@code |}, between which trips run on no railway, such as
 * a metro hop between two rail stations: trips are cut between them (#244). The {@code ## } heading above a rule is
 * its group.
 */
final class NotRailRules {

    private static final String RULES_RESOURCE = "/not-rail.txt";
    private static final int RULE_FIELDS = 3;
    private static final String EDGE_SEPARATOR = "|";

    enum Kind {
        AGENCY("agency"), ROUTE("route"), STOP_PREFIX("stop-prefix"), STOP_TYPE("stop-type"),
        STOP("stop"), EDGE("edge");

        private final String keyword;

        Kind(String keyword) {
            this.keyword = keyword;
        }
    }

    record Rule(String source, Kind kind, String value, String group) {

        /** The rule as its line has it, for the admin panel. */
        String text() {
            return source + ";" + kind.keyword + ";" + value;
        }
    }

    private final List<Rule> rules;
    // source -> agency name or route name -> the first rule that names it
    private final Map<String, Map<String, Rule>> agencyRules = new HashMap<>();
    private final Map<String, Map<String, Rule>> routeRules = new HashMap<>();
    // source -> raw stop ID -> rule: a feed may have a thousand, looked up for every stop_times row
    private final Map<String, Map<String, Rule>> stopRules = new HashMap<>();
    // source -> "from|to" in both orders -> rule
    private final Map<String, Map<String, Rule>> edgeRules = new HashMap<>();

    NotRailRules() {
        rules = ResourceLines.readUnderHeadings(RULES_RESOURCE).stream()
                .map(line -> parse(line.line(), line.heading())).toList();
        for (Rule rule : rules) {
            if (rule.kind == Kind.AGENCY) {
                agencyRules.computeIfAbsent(rule.source, k -> new HashMap<>()).putIfAbsent(rule.value, rule);
            } else if (rule.kind == Kind.ROUTE) {
                routeRules.computeIfAbsent(rule.source, k -> new HashMap<>()).putIfAbsent(rule.value, rule);
            } else if (rule.kind == Kind.STOP) {
                stopRules.computeIfAbsent(rule.source, k -> new HashMap<>()).put(rule.value, rule);
            } else if (rule.kind == Kind.EDGE) {
                String[] stops = rule.value.split(Pattern.quote(EDGE_SEPARATOR));
                Map<String, Rule> sourceEdges = edgeRules.computeIfAbsent(rule.source, k -> new HashMap<>());
                sourceEdges.put(edgeKey(stops[0], stops[1]), rule);
                sourceEdges.put(edgeKey(stops[1], stops[0]), rule);
            }
        }
    }

    private static String edgeKey(String fromStopId, String toStopId) {
        return fromStopId + EDGE_SEPARATOR + toStopId;
    }

    /** The rule that makes every route of the agency not rail. */
    Optional<Rule> ofAgency(String source, String agencyName) {
        return Optional.ofNullable(agencyRules.getOrDefault(source, Map.of()).get(agencyName));
    }

    /** The rule that makes every route of that name not rail: its short name, or its long name if it has none. */
    Optional<Rule> ofRoute(String source, String routeName) {
        return routeName == null ? Optional.empty()
                : Optional.ofNullable(routeRules.getOrDefault(source, Map.of()).get(routeName));
    }

    /** The rule that makes every trip of the route not rail, by its agency or its name. */
    Optional<Rule> of(String source, RailRoute route) {
        Optional<Rule> ofAgency = route.operator() == null ? Optional.empty() : ofAgency(source, route.operator());
        return ofAgency.isPresent() ? ofAgency : ofRoute(source, route.name());
    }

    /** The feed's rules that make a trip not rail by a stop it calls at. */
    List<Rule> coachStopRules(String source) {
        return rules.stream().filter(rule -> rule.source.equals(source)
                && (rule.kind == Kind.STOP_PREFIX || rule.kind == Kind.STOP_TYPE)).toList();
    }

    /** The raw IDs of the feed's stops that make a trip calling at them not rail, with their rules. */
    Map<String, Rule> coachStops(String source, Collection<GtfsStop> stops) {
        Map<String, Rule> coachStops = new HashMap<>();
        // the feed's rules outside, as most feeds have none and up to 500,000 stops
        coachStopRules(source).forEach(rule -> stops.stream()
                .filter(stop -> rule.kind == Kind.STOP_PREFIX
                        ? stop.stopId().startsWith(rule.value) : rule.value.equals(stop.vehicleType()))
                .forEach(stop -> coachStops.putIfAbsent(stop.stopId(), rule)));
        return coachStops;
    }

    /** The raw stop IDs at which the feed's trips are cut, with their rules. */
    Map<String, Rule> cutStops(String source) {
        return stopRules.getOrDefault(source, Map.of());
    }

    /** The rule that cuts the feed's trips between the two raw stops, in either direction. */
    Optional<Rule> cutBetween(String source, String fromStopId, String toStopId) {
        Map<String, Rule> sourceEdges = edgeRules.get(source);
        return sourceEdges == null ? Optional.empty()
                : Optional.ofNullable(sourceEdges.get(edgeKey(fromStopId, toStopId)));
    }

    /** The raw stop IDs at which one of the feed's {@link #cutBetween} rules ends. */
    Set<String> cutEdgeStops(String source) {
        Set<String> stops = new HashSet<>();
        edgeRules.getOrDefault(source, Map.of()).keySet()
                .forEach(key -> stops.addAll(List.of(key.split(Pattern.quote(EDGE_SEPARATOR)))));
        return stops;
    }

    /** The raw stop IDs the feed's stop and edge rules name, which the feed must have. */
    Set<String> namedStops(String source) {
        Set<String> named = new HashSet<>(cutStops(source).keySet());
        named.addAll(cutEdgeStops(source));
        return named;
    }

    // Format: source;agency;agency_name, source;route;route name, source;stop-prefix;raw stop ID prefix,
    // source;stop-type;vehicle_type of the stop, source;stop;raw stop ID
    // or source;edge;raw stop ID|raw stop ID
    private static Rule parse(String line, String group) {
        String[] fields = line.split(";", RULE_FIELDS);
        if (fields.length != RULE_FIELDS || fields[2].isBlank()) {
            throw new IllegalStateException("Invalid not-rail rule: " + line);
        }
        Kind kind = Arrays.stream(Kind.values()).filter(k -> k.keyword.equals(fields[1].strip())).findFirst()
                .orElseThrow(() -> new IllegalStateException("Invalid not-rail rule: " + line));
        if (kind == Kind.EDGE && fields[2].strip().split(Pattern.quote(EDGE_SEPARATOR)).length != 2) {
            throw new IllegalStateException("Invalid not-rail rule: " + line);
        }
        return new Rule(fields[0].strip(), kind, fields[2].strip(), group);
    }
}
