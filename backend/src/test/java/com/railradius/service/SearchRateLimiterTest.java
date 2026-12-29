package com.railradius.service;

import com.github.benmanes.caffeine.cache.Cache;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.concurrent.atomic.AtomicLong;

import static com.railradius.service.Eventually.eventually;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class SearchRateLimiterTest {

    private static final String IP = "192.0.2.1";
    private static final long NANOS_PER_SECOND = 1_000_000_000L;
    // The costs over the 4 weeks of a search with 10 transfers and a 360-min max wait, and of a 2-transfer search at a
    // 180-min max wait
    private static final int BIG_COST = 36;
    private static final int TWO_TRANSFER_COST = 4;
    private static final int MAX_WAIT_MINUTES = 360;
    private static final int TABLE_WAIT_MINUTES = 180;

    private static final SearchOptions BIG_SEARCH = options(SearchOptions.MAX_TRANSFERS, MAX_WAIT_MINUTES);

    private final AtomicLong nowNanos = new AtomicLong();

    @Test
    void searchOverTheBudgetIsTurnedAwayWithTheSecondsUntilItFits() {
        SearchRateLimiter limiter = new SearchRateLimiter(BIG_COST, 1, nowNanos::get);
        limiter.charge(IP, BIG_SEARCH);
        nowNanos.addAndGet(2 * NANOS_PER_SECOND);

        assertThatThrownBy(() -> limiter.charge(IP, options(2, TABLE_WAIT_MINUTES)))
                .isInstanceOf(SearchRefusal.class)
                .hasMessageContaining("try again in 2 s");
    }

    @Test
    void budgetRefillsOverTime() {
        SearchRateLimiter limiter = new SearchRateLimiter(BIG_COST, 1, nowNanos::get);
        limiter.charge(IP, BIG_SEARCH);
        nowNanos.addAndGet(TWO_TRANSFER_COST * NANOS_PER_SECOND);

        assertThatCode(() -> limiter.charge(IP, options(2, TABLE_WAIT_MINUTES))).doesNotThrowAnyException();
    }

    @Test
    void searchesWithMoreTransfersCostMore() {
        SearchRateLimiter limiter = new SearchRateLimiter(BIG_COST, 1, nowNanos::get);
        for (int i = 0; i < BIG_COST / TWO_TRANSFER_COST; i++) limiter.charge(IP, options(2, TABLE_WAIT_MINUTES));

        assertThatThrownBy(() -> limiter.charge(IP, options(2, TABLE_WAIT_MINUTES)))
                .isInstanceOf(SearchRefusal.class);
    }

    @Test
    void eachIpHasItsOwnBudget() {
        SearchRateLimiter limiter = new SearchRateLimiter(BIG_COST, 1, nowNanos::get);
        limiter.charge(IP, BIG_SEARCH);

        assertThatCode(() -> limiter.charge("192.0.2.2", BIG_SEARCH)).doesNotThrowAnyException();
    }

    @Test
    void ipv6AddressesInOneSlash64ShareABudget() {
        SearchRateLimiter limiter = new SearchRateLimiter(BIG_COST, 1, nowNanos::get);
        limiter.charge("2001:db8:1:2::1", BIG_SEARCH);

        assertThatThrownBy(() -> limiter.charge("2001:db8:1:2::2", BIG_SEARCH))
                .isInstanceOf(SearchRefusal.class);
        assertThatCode(() -> limiter.charge("2001:db8:1:3::1", BIG_SEARCH))
                .doesNotThrowAnyException();
    }

    // GHSA-m28v-3g6m-6r3p: the /64s of one /48 together get 4 clients' budgets, not 65,536
    @Test
    void ipv6Slash64sOfOneSlash48ShareTheNetworksBudget() {
        SearchRateLimiter limiter = new SearchRateLimiter(BIG_COST, 1, nowNanos::get);
        for (int subnet = 1; subnet <= 4; subnet++) {
            limiter.charge("2001:db8:1:" + subnet + "::1", BIG_SEARCH);
        }

        assertThatThrownBy(() -> limiter.charge("2001:db8:1:5::1", BIG_SEARCH))
                .isInstanceOf(SearchRefusal.class);
        assertThatCode(() -> limiter.charge("2001:db8:2:5::1", BIG_SEARCH))
                .doesNotThrowAnyException();
    }

    @Test
    void aChargeTheNetworkCanNotCoverTakesNothingFromTheClient() {
        SearchRateLimiter limiter = new SearchRateLimiter(BIG_COST, 1, nowNanos::get);
        for (int subnet = 1; subnet <= 4; subnet++) {
            limiter.charge("2001:db8:1:" + subnet + "::1", BIG_SEARCH);
        }
        assertThatThrownBy(() -> limiter.charge("2001:db8:1:5::1", BIG_SEARCH))
                .isInstanceOf(SearchRefusal.class);
        // Refilled enough for the network, not for a client that had paid before
        nowNanos.addAndGet(BIG_COST / 4 * NANOS_PER_SECOND + NANOS_PER_SECOND);

        assertThatCode(() -> limiter.charge("2001:db8:1:5::1", BIG_SEARCH))
                .doesNotThrowAnyException();
    }

    @Test
    void longerMaxWaitsAtChangesCostMore() {
        SearchRateLimiter limiter = new SearchRateLimiter(BIG_COST, 1, nowNanos::get);
        limiter.charge(IP, BIG_SEARCH);

        assertThatThrownBy(() -> limiter.charge(IP, options(SearchOptions.MAX_TRANSFERS, 0)))
                .hasMessageContaining("try again in 18 s");
        assertThatThrownBy(() -> limiter.charge(IP, options(SearchOptions.MAX_TRANSFERS, TABLE_WAIT_MINUTES)))
                .hasMessageContaining("try again in 27 s");
        assertThatThrownBy(() -> limiter.charge(IP, BIG_SEARCH))
                .hasMessageContaining("try again in 36 s");
    }

    // The privacy policy promises an IP address is gone at the latest 200 s, the refill time, after the last search
    @Test
    void anIdleClientsBucketIsDroppedOnTimeWithoutAnotherRequest() throws InterruptedException {
        // Refilled in 1 s, so the bucket expires 1 s after its last use
        SearchRateLimiter limiter = new SearchRateLimiter(BIG_COST, BIG_COST, System::nanoTime);
        limiter.chargeLookup(IP);
        assertThat(bucketCount(limiter)).isEqualTo(1);

        assertThat(eventually(() -> bucketCount(limiter) == 0)).isTrue();
    }

    // A bucket holds its client's address for as long as it takes to refill
    @Test
    void settingsThatKeepAnAddressLongerThanThePrivacyPolicyAllowsAreRefused() {
        assertThatThrownBy(() -> new SearchRateLimiter(201, 1)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new SearchRateLimiter(200, 0.5)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new SearchRateLimiter(200, 0)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new SearchRateLimiter(200, -1)).isInstanceOf(IllegalArgumentException.class);
        assertThatCode(() -> new SearchRateLimiter(1000, 5)).doesNotThrowAnyException();
    }

    @Test
    void searchesOverTheWholeTimetableOrWithinAJourneyLimitCostMore() {
        SearchOptions fourWeeks = options(3, TABLE_WAIT_MINUTES);
        assertCosts(8, fourWeeks);
        assertCosts(13, wholeTimetable(3));
        assertCosts(12, fourWeeks.withMaxJourneyMins(24 * 60));
        assertCosts(12, wholeTimetable(3).withMaxJourneyMins(24 * 60));
        // The shorter the limit, the less there is to search
        assertCosts(6, fourWeeks.withMaxJourneyMins(9 * 60));
        assertCosts(1, fourWeeks.withMaxJourneyMins(30));
    }

    @Test
    void theNetworkReachCostsTheSameWhateverTheHorizon() {
        SearchOptions network = new SearchOptions("alpha:A1", 3, 0, TABLE_WAIT_MINUTES, NetworkMode.NETWORK,
                SearchHorizon.WHOLE_TIMETABLE);

        assertCosts(8, network);
    }

    @Test
    void aSearchThatCostsMoreThanTheBudgetTakesAllOfIt() {
        SearchRateLimiter limiter = new SearchRateLimiter(100, 1, nowNanos::get);
        limiter.charge(IP, BIG_SEARCH.withMaxJourneyMins(24 * 60));

        assertThatThrownBy(() -> limiter.chargeLookup(IP)).hasMessageContaining("try again in 1 s");
    }

    // With an empty budget that refills 1 a second, the wait is the cost
    private void assertCosts(int cost, SearchOptions options) {
        SearchRateLimiter limiter = new SearchRateLimiter(BIG_COST, 1, nowNanos::get);
        for (int i = 0; i < BIG_COST; i++) limiter.chargeLookup(IP);

        assertThatThrownBy(() -> limiter.charge(IP, options)).hasMessageContaining("try again in " + cost + " s");
    }

    private static SearchOptions wholeTimetable(int maxTransfers) {
        return new SearchOptions("alpha:A1", maxTransfers, 0, TABLE_WAIT_MINUTES, NetworkMode.LIVE,
                SearchHorizon.WHOLE_TIMETABLE);
    }

    private static SearchOptions options(int maxTransfers, int maxTransferMinutes) {
        return new SearchOptions("alpha:A1", maxTransfers, 0, maxTransferMinutes, NetworkMode.LIVE,
                SearchHorizon.FOUR_WEEKS);
    }

    // The buckets in memory, expired ones not yet removed included
    private static long bucketCount(SearchRateLimiter limiter) {
        return ((Cache<?, ?>) ReflectionTestUtils.getField(limiter, "buckets")).estimatedSize();
    }
}
