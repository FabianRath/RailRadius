package com.railradius.service;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.github.benmanes.caffeine.cache.Scheduler;
import com.railradius.util.ClientKeys;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.Optional;
import java.util.function.LongSupplier;

/**
 * A search budget per client ({@link ClientKeys#rateLimitKey}, so IPv6 per /64) that refills over time (token
 * bucket), and for IPv6 a larger one per /48 ({@link ClientKeys#networkKey}) that all its /64s share, so rotating
 * through a /48 doesn't give 65,536 budgets (GHSA-m28v-3g6m-6r3p). A charge takes from both or neither. A search
 * costs more the more transfers and the longer a max wait at changes it has, since that is what makes it slow; a
 * request answered without searching (a stored result, a ride list's journey, a browser search's report) costs 1.
 */
@Component
@Slf4j
public class SearchRateLimiter {

    // A search's processor time on the full data per max transfers at a 0-180 min wait at changes, the engine's and what
    // sending takes, in units of about 24 ms, at least 1 (docs/HOSTING.md, "Server since the new engine"). One entry per
    // allowed max transfers, 0 to SearchOptions.MAX_TRANSFERS
    private static final int[] COST_BY_MAX_TRANSFERS = {1, 1, 4, 8, 11, 13, 15, 19, 23, 24, 27};
    // Over the whole timetable instead of the 4 weeks: 1.4 to 2 times as much
    private static final double WHOLE_TIMETABLE_FACTOR = 1.6;
    // The table for a search within a journey limit, for either horizon: it has no first pass that tells it what to
    // leave out (docs/architecture/search.md)
    private static final int[] COST_WITHIN_JOURNEY_LIMIT = {1, 1, 4, 12, 25, 54, 93, 138, 179, 212, 250};
    // Its time grows about linearly with the limit, and hardly from here on
    private static final int FULL_COST_JOURNEY_MINUTES = 18 * 60;
    // The time grows about linearly with the max wait at changes (S34): the cost scales with the max wait plus this, so
    // a 0-min max wait costs 2/3 of the table and the 360-min maximum 4/3
    private static final int WAIT_COST_OFFSET_MINUTES = 360;
    private static final int TABLE_WAIT_MINUTES = 180;
    private static final double NANOS_PER_SECOND = 1e9;
    // Answers without a search, a stored result sent again or a journey built and routed along the tracks, take little
    // work each but not none: free, a client could ask for them as fast as it likes (GHSA-2h6g-c256-qxxw)
    private static final int LOOKUP_COST = 1;
    // A /48's budget and refill are this many clients': one subscriber's /48 can't rotate to fresh budgets, yet a few
    // visitors of a carrier whose devices share a /48 don't crowd each other out
    private static final int NETWORK_BUDGET_FACTOR = 4;
    // Clients rotating addresses add a bucket per key; dropping one only gives its key a full budget, as rotating would
    private static final long MAX_BUCKETS = 100_000;

    private final int capacity;
    private final double refillPerSecond;
    private final LongSupplier nanoTime;
    private final Cache<String, Bucket> buckets;

    @Autowired
    public SearchRateLimiter(@Value("${railradius.search.rate-limit.capacity:200}") int capacity,
                             @Value("${railradius.search.rate-limit.refill-per-second:1}") double refillPerSecond) {
        this(capacity, refillPerSecond, System::nanoTime);
        // A bucket is keyed by the client's address and kept until it is full again
        if (!(refillPerSecond > 0 && capacity <= refillPerSecond * ClientKeys.MAX_KEPT_SECONDS)) {
            throw new IllegalArgumentException("search.rate-limit: a capacity of " + capacity + " refilled at "
                    + refillPerSecond + " a second keeps an IP address longer than the "
                    + ClientKeys.MAX_KEPT_SECONDS + " s the privacy policy allows");
        }
    }

    SearchRateLimiter(int capacity, double refillPerSecond, LongSupplier nanoTime) {
        this.capacity = capacity;
        this.refillPerSecond = refillPerSecond;
        this.nanoTime = nanoTime;
        // A bucket idle this long is full again, so dropping it changes nothing. Its key is the client's IP address,
        // which the privacy policy promises is gone then: the scheduler drops it on time, where Caffeine alone would
        // wait for the next request to clean up
        long refillSeconds = (long) Math.ceil(capacity / refillPerSecond);
        this.buckets = Caffeine.newBuilder()
                .expireAfterAccess(Duration.ofSeconds(refillSeconds))
                .maximumSize(MAX_BUCKETS)
                .ticker(nanoTime::getAsLong)
                .scheduler(Scheduler.systemScheduler())
                .build();
    }

    /**
     * Takes the cost of a search, by its max transfers, max wait at changes, horizon and journey limit, from the
     * client's budget. One that costs more than a whole budget takes all of it, or nobody could run it.
     *
     * @throws SearchRefusal if the budget is too low; nothing is taken then
     */
    public void charge(String clientIp, SearchOptions options) {
        take(clientIp, Math.min(capacity, costOf(options)));
    }

    /**
     * Takes the cost of an answer without a search, a stored result ({@link SearchAdmission}) or a journey from a
     * browser's ride list ({@link RideListJourneys}), from the client's budget.
     *
     * @throws SearchRefusal if the budget is too low; nothing is taken then
     */
    public void chargeLookup(String clientIp) {
        take(clientIp, LOOKUP_COST);
    }

    // One lock for all buckets, so a client's and its network's budget are checked and taken together
    private synchronized void take(String clientIp, int cost) {
        Bucket client = buckets.get(ClientKeys.rateLimitKey(clientIp), clientKey -> new Bucket(1));
        Optional<Bucket> network = ClientKeys.networkKey(clientIp)
                .map(networkKey -> buckets.get(networkKey, key -> new Bucket(NETWORK_BUDGET_FACTOR)));
        long waitSeconds = Math.max(client.secondsUntil(cost),
                network.map(bucket -> bucket.secondsUntil(cost)).orElse(0L));
        if (waitSeconds > 0) {
            log.info("Request turned away by the rate limit, {} s until it fits", waitSeconds);
            throw SearchRefusal.tooManySearches(waitSeconds);
        }
        client.deduct(cost);
        network.ifPresent(bucket -> bucket.deduct(cost));
    }

    private static int costOf(SearchOptions options) {
        double cost;
        if (options.maxJourneyMins() != SearchOptions.NO_JOURNEY_LIMIT) {
            cost = COST_WITHIN_JOURNEY_LIMIT[options.maxTransfers()]
                    * Math.min(1, (double) options.maxJourneyMins() / FULL_COST_JOURNEY_MINUTES);
        } else {
            // Without times the horizon changes nothing
            boolean isWhole = options.horizon() == SearchHorizon.WHOLE_TIMETABLE && options.mode().hasTimes();
            cost = COST_BY_MAX_TRANSFERS[options.maxTransfers()] * (isWhole ? WHOLE_TIMETABLE_FACTOR : 1);
        }
        double waitFactor = (double) (options.maxTransferMins() + WAIT_COST_OFFSET_MINUTES)
                / (TABLE_WAIT_MINUTES + WAIT_COST_OFFSET_MINUTES);
        return Math.max(1, (int) Math.round(cost * waitFactor));
    }

    /** A budget of {@code clients} times a client's, refilled as fast; guarded by the limiter's lock. */
    private final class Bucket {

        private final double bucketCapacity;
        private final double bucketRefillPerSecond;
        private double tokens;
        private long updatedNanos = nanoTime.getAsLong();

        Bucket(int clients) {
            bucketCapacity = (double) capacity * clients;
            bucketRefillPerSecond = refillPerSecond * clients;
            tokens = bucketCapacity;
        }

        /** Refills, then returns 0 if the budget covers the cost, else the seconds until it does. */
        long secondsUntil(int cost) {
            long nowNanos = nanoTime.getAsLong();
            tokens = Math.min(bucketCapacity,
                    tokens + (nowNanos - updatedNanos) / NANOS_PER_SECOND * bucketRefillPerSecond);
            updatedNanos = nowNanos;
            return tokens >= cost ? 0 : (long) Math.ceil((cost - tokens) / bucketRefillPerSecond);
        }

        void deduct(int cost) {
            tokens -= cost;
        }
    }
}
