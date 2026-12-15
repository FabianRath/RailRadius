package com.railradius.service;

import com.railradius.util.ResourceLines;

import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

/**
 * Route types a feed gets wrong, from {@code route-types.txt} (#244): commuter railways filed as trams (KTM Komuter,
 * the SRT Red Lines), so the loader keeps them as rail. A rule names the agency by its {@code agency_id}, as some
 * feeds' agency names hold the field separator.
 */
final class RouteTypes {

    private static final String RESOURCE = "/route-types.txt";
    private static final int FIELDS = 4;

    private record Key(String source, String agencyId, int routeType) {}

    private record Rule(Key key, int fixedType) {}

    private final Map<Key, Integer> fixedTypes;

    RouteTypes() {
        fixedTypes = ResourceLines.read(RESOURCE).stream()
                .map(RouteTypes::parse)
                .collect(Collectors.toUnmodifiableMap(Rule::key, Rule::fixedType));
    }

    /** The route's type as the loader takes it: the rule's if one matches, else the feed's. */
    int of(String source, String agencyId, int routeType) {
        return fixedTypes.getOrDefault(new Key(source, agencyId == null ? "" : agencyId, routeType), routeType);
    }

    // Format: source;agency_id;route_type;fixed route_type
    private static Rule parse(String line) {
        List<String> fields = Arrays.stream(line.split(";")).map(String::strip).toList();
        if (fields.size() != FIELDS) throw new IllegalStateException("Invalid route type rule: " + line);
        return new Rule(new Key(fields.get(0), fields.get(1), Integer.parseInt(fields.get(2))),
                Integer.parseInt(fields.get(3)));
    }
}
