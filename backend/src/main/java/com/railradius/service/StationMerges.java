package com.railradius.service;

import com.railradius.model.Station;
import lombok.extern.slf4j.Slf4j;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * The station merges decided so far, before {@link RailNetwork#mergeStations} applies them: each alias with the station
 * it goes into, which can become an alias itself. A pair of stops stands for the stations they are part of by now, so
 * what a rule finds between two stops counts whichever of them an earlier merge kept.
 */
@Slf4j
final class StationMerges {

    // A platform, track or side listed as a stop of its own, without a parent station (#77): "(Platform 1)",
    // "(Peron 9)", "Gl. 1a", MARC's "MARC eb"
    private static final Pattern PLATFORM_SUFFIX = Pattern.compile(
            "\\s*\\((?:platform|peron)\\b[^)]*\\)\\s*$|\\s+(?:Gl\\.|Gleis)\\s*\\d+\\s?[a-z]?$|\\s+MARC\\s+[ewns]b$",
            Pattern.CASE_INSENSITIVE);

    private final RailNetwork network;
    private final Map<String, String> aliasToCanonical = new HashMap<>();
    // Station -> the stops merged into it, itself included, for the stations something was merged into
    private final Map<String, List<Station>> members = new HashMap<>();
    // Station -> the trips that let passengers on or off at one of its stops, for the stations asked for
    private final Map<String, Set<String>> trips = new HashMap<>();

    StationMerges(RailNetwork network) {
        this.network = network;
    }

    /** The name without the platform, track or side it names. */
    static String withoutPlatform(String name) {
        return PLATFORM_SUFFIX.matcher(name).replaceFirst("").trim();
    }

    /**
     * Merges the two stations into the better connected one. Not if they are one already, nor if a trip lets passengers
     * on or off at both: a train that calls at two places is proof that they are two.
     */
    boolean merge(StationPair pair, String reason) {
        Station s1 = stationOf(pair.s1());
        Station s2 = stationOf(pair.s2());
        if (s1 == s2) return false;
        if (shareTrip(s1, s2)) {
            log.debug("  Kept apart, as a trip calls at both: {} ({}) and {} ({}) [{}]", s1.getId(), s1.getName(),
                    s2.getId(), s2.getName(), reason);
            return false;
        }
        Station canonical = betterConnected(StationPair.of(s1, s2));
        Station alias = canonical == s1 ? s2 : s1;
        mergeInto(alias, canonical);
        log.info("  MERGED: '{}' ({}) -> '{}' ({}) [{}]",
                alias.getId(), alias.getName(), canonical.getId(), canonical.getName(), reason);
        canonical.setName(withoutPlatform(canonical.getName()));
        return true;
    }

    /** Merges a stop into this station, whichever is better connected. */
    void mergeInto(Station alias, Station canonical) {
        tripsAt(canonical).addAll(tripsAt(alias));
        trips.remove(alias.getId());
        List<Station> together = members.computeIfAbsent(canonical.getId(), id -> new ArrayList<>(List.of(canonical)));
        together.addAll(members(alias));
        members.remove(alias.getId());
        aliasToCanonical.put(alias.getId(), canonical.getId());
    }

    /**
     * Merges by hand, after all rules: the stop's station and this one, which stands for all of it from now on, also
     * if a rule merged it into another.
     */
    void mergeByHand(Station stop, Station canonical) {
        Station station = stationOf(canonical);
        Station other = stationOf(stop);
        aliasToCanonical.remove(canonical.getId());
        if (station != canonical) aliasToCanonical.put(station.getId(), canonical.getId());
        if (other != station) aliasToCanonical.put(other.getId(), canonical.getId());
    }

    /** The station the stop is part of by now, itself if none. */
    Station stationOf(Station stop) {
        return network.getStation(RailNetwork.canonicalOf(stop.getId(), aliasToCanonical));
    }

    boolean isAlias(Station stop) {
        return aliasToCanonical.containsKey(stop.getId());
    }

    /** The stops that are this station by now, itself included. */
    List<Station> members(Station station) {
        return members.getOrDefault(station.getId(), List.of(station));
    }

    /** Whether a trip lets passengers on or off at both stations. */
    boolean shareTrip(Station station, Station other) {
        return !Collections.disjoint(tripsAt(station), tripsAt(other));
    }

    /** Alias -> the station it goes into, itself perhaps an alias. */
    Map<String, String> aliasToCanonical() {
        return Collections.unmodifiableMap(aliasToCanonical);
    }

    private Set<String> tripsAt(Station station) {
        return trips.computeIfAbsent(station.getId(),
                id -> network.passengerTripsAtStop(id).collect(Collectors.toCollection(HashSet::new)));
    }

    /** The station with more outgoing edges, but never a place trains only pass if the other is a stop; s1 on a tie. */
    private Station betterConnected(StationPair pair) {
        String id1 = pair.s1().getId();
        String id2 = pair.s2().getId();
        boolean isStop1 = network.isPassengerStop(id1);
        if (isStop1 != network.isPassengerStop(id2)) return isStop1 ? pair.s1() : pair.s2();
        return network.getNeighbors(id1).size() >= network.getNeighbors(id2).size() ? pair.s1() : pair.s2();
    }
}
