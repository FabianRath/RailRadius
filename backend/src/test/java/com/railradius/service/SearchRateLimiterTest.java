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
    // The costs of the biggest search (10 transfers, 360-min max wait) and of a 2-transfer search at a 180-min max wait
    private static final int BIG_COST = 36;
    private static final int TWO_TRANSFER_COST = 4;
    private static final int MAX_WAIT_MINUTES = 360;
    private static final int TABLE_WAIT_MINUTES = 180;

    private final AtomicLong nowNanos = new AtomicLong();

    @Test
    void searchOverTheBudgetIsTurnedAwayWithTheSecondsUntilItFits() {
        SearchRateLimiter limiter = new SearchRateLimiter(BIG_COST, 1, nowNanos::get);
        limiter.charge(IP, options(SearchOptions.MAX_TRANSFERS, MAX_WAIT_MINUTES));
        nowNanos.addAndGet(2 * NANOS_PER_SECOND);

        assertThatThrownBy(() -> limiter.charge(IP, options(2, TABLE_WAIT_MINUTES)))
                .isInstanceOf(SearchRefusal.class)
                .hasMessageContaining("try again in 2 s");
    }

    @Test
    void budgetRefillsOverTime() {
        SearchRateLimiter limiter = new SearchRateLimiter(BIG_COST, 1, nowNanos::get);
        limiter.charge(IP, options(SearchOptions.MAX_TRANSFERS, MAX_WAIT_MINUTES));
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
        limiter.charge(IP, options(SearchOptions.MAX_TRANSFERS, MAX_WAIT_MINUTES));

        assertThatCode(() -> limiter.charge("192.0.2.2", options(SearchOptions.MAX_TRANSFERS, MAX_WAIT_MINUTES))).doesNotThrowAnyException();
    }

    @Test
    void ipv6AddressesInOneSlash64ShareABudget() {
        SearchRateLimiter limiter = new SearchRateLimiter(BIG_COST, 1, nowNanos::get);
        limiter.charge("2001:db8:1:2::1", options(SearchOptions.MAX_TRANSFERS, MAX_WAIT_MINUTES));

        assertThatThrownBy(() -> limiter.charge("2001:db8:1:2::2", options(SearchOptions.MAX_TRANSFERS, MAX_WAIT_MINUTES)))
                .isInstanceOf(SearchRefusal.class);
        assertThatCode(() -> limiter.charge("2001:db8:1:3::1", options(SearchOptions.MAX_TRANSFERS, MAX_WAIT_MINUTES)))
                .doesNotThrowAnyException();
    }

    // GHSA-m28v-3g6m-6r3p: the /64s of one /48 together get 4 clients' budgets, not 65,536
    @Test
    void ipv6Slash64sOfOneSlash48ShareTheNetworksBudget() {
        SearchRateLimiter limiter = new SearchRateLimiter(BIG_COST, 1, nowNanos::get);
        for (int subnet = 1; subnet <= 4; subnet++) {
            limiter.charge("2001:db8:1:" + subnet + "::1", options(SearchOptions.MAX_TRANSFERS, MAX_WAIT_MINUTES));
        }

        assertThatThrownBy(() -> limiter.charge("2001:db8:1:5::1", options(SearchOptions.MAX_TRANSFERS, MAX_WAIT_MINUTES)))
                .isInstanceOf(SearchRefusal.class);
        assertThatCode(() -> limiter.charge("2001:db8:2:5::1", options(SearchOptions.MAX_TRANSFERS, MAX_WAIT_MINUTES)))
                .doesNotThrowAnyException();
    }

    @Test
    void aChargeTheNetworkCanNotCoverTakesNothingFromTheClient() {
        SearchRateLimiter limiter = new SearchRateLimiter(BIG_COST, 1, nowNanos::get);
        for (int subnet = 1; subnet <= 4; subnet++) {
            limiter.charge("2001:db8:1:" + subnet + "::1", options(SearchOptions.MAX_TRANSFERS, MAX_WAIT_MINUTES));
        }
        assertThatThrownBy(() -> limiter.charge("2001:db8:1:5::1", options(SearchOptions.MAX_TRANSFERS, MAX_WAIT_MINUTES)))
                .isInstanceOf(SearchRefusal.class);
        // Refilled enough for the network, not for a client that had paid before
        nowNanos.addAndGet(BIG_COST / 4 * NANOS_PER_SECOND + NANOS_PER_SECOND);

        assertThatCode(() -> limiter.charge("2001:db8:1:5::1", options(SearchOptions.MAX_TRANSFERS, MAX_WAIT_MINUTES)))
                .doesNotThrowAnyException();
    }

    @Test
    void longerMaxWaitsAtChangesCostMore() {
        SearchRateLimiter limiter = new SearchRateLimiter(BIG_COST, 1, nowNanos::get);
        limiter.charge(IP, options(SearchOptions.MAX_TRANSFERS, MAX_WAIT_MINUTES));

        assertThatThrownBy(() -> limiter.charge(IP, options(SearchOptions.MAX_TRANSFERS, 0))).hasMessageContaining("try again in 18 s");
        assertThatThrownBy(() -> limiter.charge(IP, options(SearchOptions.MAX_TRANSFERS, TABLE_WAIT_MINUTES)))
                .hasMessageContaining("try again in 27 s");
        assertThatThrownBy(() -> limiter.charge(IP, options(SearchOptions.MAX_TRANSFERS, MAX_WAIT_MINUTES)))
                .hasMessageContaining("try again in 36 s");
    }

    // The privacy policy promises an IP address is gone at the latest 200 s, the refill time, after the last search
    @Test
    void anIdleClientsBucketIsDroppedOnTimeWithoutAnotherRequest() throws InterruptedException {
        // Refilled in 2 s, so the bucket expires 2 s after its last use
        SearchRateLimiter limiter = new SearchRateLimiter(BIG_COST, BIG_COST / 2.0, System::nanoTime);
        limiter.chargeLookup(IP);
        assertThat(bucketCount(limiter)).isEqualTo(1);

        assertThat(eventually(() -> bucketCount(limiter) == 0)).isTrue();
    }

    @Test
    void budgetBelowTheBiggestSearchIsRejected() {
        assertThatThrownBy(() -> new SearchRateLimiter(BIG_COST - 1, 1, nowNanos::get))
                .isInstanceOf(IllegalArgumentException.class);
        assertThat(new SearchRateLimiter(BIG_COST, 1, nowNanos::get)).isNotNull();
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
