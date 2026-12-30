package com.railradius.service;

import com.railradius.service.RailTripReader.RailRoute;
import com.railradius.service.RailTripReader.RailTrip;
import com.railradius.util.ResourceLines;
import lombok.extern.slf4j.Slf4j;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * Trips with placeholder times that no rule finds, from {@code placeholder-trips.txt} (#244), named by raw
 * {@code trip_id}, or all trips of an agency, by {@code agency_id}, whose times can't be trusted (SRT in Thailand's
 * national feed: expresses at one minute per stop, suburban trains twice as fast as they run).
 */
@Slf4j
final class PlaceholderTrips {

    private static final String RESOURCE = "/placeholder-trips.txt";
    private static final String AGENCY = "agency";
    private static final int TRIP_FIELDS = 2;
    private static final int AGENCY_FIELDS = 3;

    /** One line: a trip, or with {@code agency} set, an agency. */
    private record Rule(String source, String id, boolean agency) {}

    private final List<Rule> rules;

    PlaceholderTrips() {
        rules = ResourceLines.read(RESOURCE).stream().map(PlaceholderTrips::parse).toList();
    }

    /** The raw trip IDs the file names for the source. */
    Set<String> tripsOf(String source) {
        return idsOf(source, false);
    }

    /** The agency IDs the file names for the source. */
    Set<String> agenciesOf(String source) {
        return idsOf(source, true);
    }

    /** Takes the source's named trips and those of its named agencies out of its rail trips. */
    void dropFrom(Map<String, RailTrip> trips, Map<String, RailRoute> routes, String source) {
        Set<String> namedTrips = tripsOf(source);
        Set<String> agencies = agenciesOf(source);
        if (namedTrips.isEmpty() && agencies.isEmpty()) return;
        int before = trips.size();
        List<String> unknown = namedTrips.stream().filter(tripId -> trips.remove(tripId) == null).sorted().toList();
        trips.values().removeIf(trip -> {
            String agencyId = routes.get(trip.routeId()).agencyId();
            // routes.txt may leave it out, and the set takes no null
            return agencyId != null && agencies.contains(agencyId);
        });
        log.info("  Dropped {} trips with placeholder times (placeholder-trips.txt)", before - trips.size());
        if (!unknown.isEmpty()) {
            FeedWarnings.warn(log, "  placeholder-trips.txt names trips the feed lacks: {}", unknown);
        }
    }

    private Set<String> idsOf(String source, boolean agency) {
        return rules.stream().filter(rule -> rule.source().equals(source) && rule.agency() == agency)
                .map(Rule::id).collect(Collectors.toUnmodifiableSet());
    }

    // Format: source;trip_id or source;agency;agency_id
    private static Rule parse(String line) {
        List<String> fields = ResourceLines.fields(line);
        if (fields.size() == TRIP_FIELDS) return new Rule(fields.get(0), fields.get(1), false);
        if (fields.size() == AGENCY_FIELDS && fields.get(1).equals(AGENCY)) {
            return new Rule(fields.get(0), fields.get(2), true);
        }
        throw new IllegalStateException("Invalid placeholder trip: " + line);
    }
}
