package com.railradius.service;

import java.time.Duration;
import java.util.Map;
import java.util.function.Consumer;

/**
 * The search with times: the Java search or the Rust engine (#273), which find exactly the same until the Java one
 * is removed.
 */
interface TimedSearch {

    /**
     * Per station the fastest path for each transfer count that is faster than every path with fewer transfers,
     * ordered by ascending transfers; the start station has an empty path. After each round, roundPaths gets the path
     * that round added to each station it added one to (never the start station).
     *
     * @throws SearchRefusal if the search runs past its deadline; it returns nothing then
     * @throws IllegalArgumentException for a mode without times: {@link NetworkReachSearch} searches that
     */
    CompactResult search(String startId, int maxTransfers, int minTransferMins, int maxTransferMins, NetworkMode mode,
                         SearchHorizon horizon, Duration deadline,
                         Consumer<Map<String, CompactResult.PathSummary>> roundPaths);
}
