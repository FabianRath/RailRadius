package com.railradius.service;

import com.railradius.service.GtfsStopLoader.GtfsStop;
import com.railradius.service.RailTripReader.RailRoute;
import com.railradius.service.RailTripReader.RailTrip;
import com.railradius.util.ResourceLines;
import lombok.extern.slf4j.Slf4j;

import java.util.Arrays;
import java.util.Collection;
import java.util.EnumMap;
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
@Slf4j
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
    // kind -> source -> what a rule names (an edge as "from|to" in both orders) -> the first rule that names it
    private final Map<Kind, Map<String, Map<String, Rule>>> index = new EnumMap<>(Kind.class);

    NotRailRules() {
        rules = ResourceLines.readUnderHeadings(RULES_RESOURCE).stream()
                .map(line -> parse(line.line(), line.heading())).toList();
        for (Rule rule : rules) {
            if (rule.kind == Kind.EDGE) {
                String[] stops = rule.value.split(Pattern.quote(EDGE_SEPARATOR));
                add(rule, edgeKey(stops[0], stops[1]));
                add(rule, edgeKey(stops[1], stops[0]));
            } else {
                add(rule, rule.value);
            }
        }
    }

    private void add(Rule rule, String value) {
        index.computeIfAbsent(rule.kind, k -> new HashMap<>()).computeIfAbsent(rule.source, k -> new HashMap<>())
                .putIfAbsent(value, rule);
    }

    private Map<String, Rule> bySource(Kind kind, String source) {
        return index.getOrDefault(kind, Map.of()).getOrDefault(source, Map.of());
    }

    private static String edgeKey(String fromStopId, String toStopId) {
        return fromStopId + EDGE_SEPARATOR + toStopId;
    }

    /**
     * The rule that makes every trip of the route not rail, by its agency or its name: the route's short name, or its
     * long name if it has none.
     */
    Optional<Rule> of(String source, RailRoute route) {
        // The maps of a source without rules take no null key
        Rule byAgency = route.operator() == null ? null : bySource(Kind.AGENCY, source).get(route.operator());
        if (byAgency != null || route.name() == null) return Optional.ofNullable(byAgency);
        return Optional.ofNullable(bySource(Kind.ROUTE, source).get(route.name()));
    }

    /**
     * Takes the trips of the agencies and routes the source's rules name out of its rail trips; returns them with
     * their rules.
     */
    Map<String, Rule> dropTripsFrom(Map<String, RailTrip> trips, Map<String, RailRoute> routes, String source) {
        Map<String, Rule> ruleByRoute = new HashMap<>();
        routes.forEach((routeId, route) -> of(source, route).ifPresent(rule -> ruleByRoute.put(routeId, rule)));
        Map<String, Rule> dropped = new HashMap<>();
        if (ruleByRoute.isEmpty()) return dropped;
        trips.entrySet().removeIf(entry -> {
            Rule rule = ruleByRoute.get(entry.getValue().routeId());
            if (rule != null) dropped.put(entry.getKey(), rule);
            return rule != null;
        });
        return dropped;
    }

    /** WARNs about stops the source's stop and edge rules name that its stops.txt lacks. */
    void warnOfUnknownStops(String source, Set<String> stopIds) {
        List<String> unknown = namedStops(source).stream()
                .filter(stopId -> !stopIds.contains(stopId)).sorted().toList();
        if (!unknown.isEmpty()) {
            log.warn("  {} stop(s) that not-rail rules name are not in the feed: {}", unknown.size(), unknown);
        }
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
        return bySource(Kind.STOP, source);
    }

    /** The rule that cuts the feed's trips between the two raw stops, in either direction. */
    Optional<Rule> cutBetween(String source, String fromStopId, String toStopId) {
        return Optional.ofNullable(bySource(Kind.EDGE, source).get(edgeKey(fromStopId, toStopId)));
    }

    /** The raw stop IDs at which one of the feed's {@link #cutBetween} rules ends. */
    Set<String> cutEdgeStops(String source) {
        Set<String> stops = new HashSet<>();
        bySource(Kind.EDGE, source).keySet()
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
