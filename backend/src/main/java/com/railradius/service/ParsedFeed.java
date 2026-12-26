package com.railradius.service;

import com.railradius.dto.AppliedStationOverride;
import com.railradius.dto.RemovedStation;
import com.railradius.model.Station;
import lombok.extern.slf4j.Slf4j;

import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * One feed as {@link GtfsFeedLoader} parsed it from its zip without touching the network: what it adds, in the order
 * a feed always added it. Feeds are parsed in parallel and applied one by one in file-name order (#137), so the
 * network gets the same calls in the same order as when each feed was read straight into it.
 *
 * @param minRunningDays on how many days a train of the feed must run at least ({@link RareTrainFilter})
 * @param trips        the feed's trips with the stations they use
 * @param removed      the stations only dropped trips served, in the order they were found; reported unless a kept
 *                     trip's station has the same ID by the time this feed is applied
 * @param translatedNames the other names of the trips' stations, by canonical ID, in the order they are added
 */
@Slf4j
record ParsedFeed(List<AppliedStationOverride> appliedOverrides, Optional<FeedTimespan> timespan, int minRunningDays,
                  FeedTrips trips, List<RemovedStation> removed, Map<String, Set<String>> translatedNames) {

    /** A feed that adds nothing but the station overrides it applied before it was found to be unusable. */
    static ParsedFeed unusable(List<AppliedStationOverride> appliedOverrides) {
        return new ParsedFeed(appliedOverrides, Optional.empty(), RareTrainFilter.MIN_RUNNING_DAYS, FeedTrips.NONE,
                List.of(), Map.of());
    }

    /** The names of these stations only, in the order of the names. */
    static Map<String, Set<String>> namesOf(List<Station> stations, Map<String, Set<String>> namesById) {
        Set<String> ids = stations.stream().map(Station::getId).collect(Collectors.toSet());
        Map<String, Set<String>> names = new LinkedHashMap<>();
        namesById.forEach((id, stationNames) -> {
            if (ids.contains(id)) names.put(id, stationNames);
        });
        return names;
    }

    /** Adds the feed to the network, which takes over its trips; returns the number of legs added. */
    int applyTo(RailNetwork network) {
        appliedOverrides.forEach(network::addAppliedOverride);
        timespan.ifPresent(span -> network.addFeedTimespan(span, minRunningDays));
        network.addTrips(trips);
        addRemovedStations(network);
        translatedNames.forEach(network::addTranslatedNames);
        return trips.legCount();
    }

    private void addRemovedStations(RailNetwork network) {
        Set<String> reported = new HashSet<>();
        for (RemovedStation station : removed) {
            if (network.getStation(station.getStopId()) != null || !reported.add(station.getStopId())) continue;
            network.addRemovedStation(station);
        }
        if (!reported.isEmpty()) log.info("  Not rail: {} stops served only by dropped trips", reported.size());
    }
}
