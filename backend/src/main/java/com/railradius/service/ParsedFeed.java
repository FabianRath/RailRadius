package com.railradius.service;

import com.railradius.dto.AppliedStationOverride;
import com.railradius.dto.RemovedStation;
import com.railradius.model.Connection;
import com.railradius.model.Station;
import lombok.extern.slf4j.Slf4j;

import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * One feed as {@link GtfsFeedLoader} parsed it from its zip without touching the network: what it adds, in the order
 * a feed always added it. Feeds are parsed in parallel and applied one by one in file-name order (#137), so the
 * network gets the same calls in the same order as when each feed was read straight into it.
 *
 * @param minRunningDays on how many days a train of the feed must run at least ({@link RareTrainFilter})
 * @param stations     the feed's stations by canonical ID; one enters the network once a trip uses it
 * @param removed      the stations only dropped trips served, in the order they were found; reported unless a kept
 *                     trip's station has the same ID by the time this feed is applied
 * @param seatTransfers trip pairs a passenger stays seated between, by canonical trip ID
 * @param blocks       the block of each trip that has one, by canonical trip ID; only of feeds that need them
 * @param theoretical  true for an expired feed on its rolling calendar: only the theoretical mode rides its trips
 *                     (#280)
 */
@Slf4j
record ParsedFeed(List<AppliedStationOverride> appliedOverrides, Optional<FeedTimespan> timespan, int minRunningDays,
                  Map<String, ServiceDays> services, Map<String, Station> stations, List<Trip> trips,
                  List<RemovedStation> removed, Map<String, Set<String>> translatedNames,
                  List<SeatTransfers.Pair> seatTransfers, Map<String, String> blocks,
                  boolean theoretical) {

    /** A kept trip with its stop sequence, the {@link StopAccess} there and the connections between its stops. */
    record Trip(String tripId, List<String> stopIds, byte[] access, TripInfo info, String serviceId,
                DataQuality quality, List<Connection> connections) {}

    /** A feed that adds nothing but the station overrides it applied before it was found to be unusable. */
    static ParsedFeed unusable(List<AppliedStationOverride> appliedOverrides) {
        return new ParsedFeed(appliedOverrides, Optional.empty(), RareTrainFilter.MIN_RUNNING_DAYS, Map.of(), Map.of(),
                List.of(), List.of(), Map.of(), List.of(), Map.of(), false);
    }

    /** Adds the feed to the network; returns the number of connections added. */
    int applyTo(RailNetwork network) {
        appliedOverrides.forEach(network::addAppliedOverride);
        timespan.ifPresent(span -> network.addFeedTimespan(span, minRunningDays));
        network.addServices(services);
        int connectionsAdded = 0;
        for (Trip trip : trips) {
            trip.stopIds().forEach(id -> network.addStationIfAbsent(stations.get(id)));
            network.addTrip(trip.tripId(), trip.stopIds(), trip.access(), trip.info(), trip.serviceId(),
                    trip.quality());
            if (theoretical) network.markTheoretical(trip.tripId());
            trip.connections().forEach(network::addConnection);
            connectionsAdded += trip.connections().size();
        }
        network.addSeatTransfers(seatTransfers);
        network.addBlocks(blocks);
        addRemovedStations(network);
        translatedNames.forEach((id, names) -> {
            if (network.getStation(id) != null) network.addTranslatedNames(id, names);
        });
        return connectionsAdded;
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
