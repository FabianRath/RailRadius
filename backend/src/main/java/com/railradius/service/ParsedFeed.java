package com.railradius.service;

import com.railradius.dto.AppliedStationOverride;
import com.railradius.dto.RemovedStation;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * One feed as {@link FeedReader} parsed it from its zip without touching the network: what it adds, in the order
 * a feed always added it. Feeds are parsed in parallel and applied one by one in file-name order (#137), so the
 * network gets the same calls in the same order as when each feed was read straight into it.
 *
 * @param minRunningDays on how many days a train of the feed must run at least ({@link RareTrainFilter})
 * @param trips        the feed's trips with the stations they use
 * @param removed      the stations only dropped trips served, in the order they were found; reported unless a kept
 *                     trip's station has the same ID by the time this feed is applied
 * @param translatedNames the other names of the trips' stations, by canonical ID, in the order they are added
 * @param changeMinutes   the least minutes a change takes at the trips' stations that the feed publishes (#422)
 * @param days         the build days on which parsing the zip gives this
 */
record ParsedFeed(List<AppliedStationOverride> appliedOverrides, Optional<FeedTimespan> timespan, int minRunningDays,
                  FeedTrips trips, List<RemovedStation> removed, Map<String, Set<String>> translatedNames,
                  Map<String, Integer> changeMinutes, BuildDays days) {

    /** Build days as epoch days, both included. */
    record BuildDays(int first, int last) {

        /** For a result the build day went into. */
        static BuildDays only(int day) {
            return new BuildDays(day, day);
        }

        /** For a feed that has not expired: the same on every day until it does. */
        static BuildDays upTo(int lastDay) {
            return new BuildDays(Integer.MIN_VALUE, lastDay);
        }

        boolean contains(int day) {
            return day >= first && day <= last;
        }
    }

    /** A feed that adds nothing but the station overrides it applied before it was found to be unusable. */
    static ParsedFeed unusable(List<AppliedStationOverride> appliedOverrides) {
        return new ParsedFeed(appliedOverrides, Optional.empty(), RareTrainFilter.MIN_RUNNING_DAYS, FeedTrips.NONE,
                List.of(), Map.of(), Map.of(), BuildDays.upTo(Integer.MAX_VALUE));
    }
}
