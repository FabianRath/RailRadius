package com.railradius.service;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;

import static com.railradius.service.GtfsTestFixtures.liveOptions;
import static org.assertj.core.api.Assertions.assertThat;

class InFlightSearchesTest {

    private static final int ROUNDS = 3_000;
    private static final Duration WAIT_CHECK = Duration.ofMillis(100);
    private static final SearchOptions KEY =
            liveOptions("alpha:A1", 1);

    /** Many rounds, as the moment between the failure and the end of the failed search is short. */
    @Test
    void whoSearchesAgainRightAfterAFailureSearchesAnew(@TempDir Path tempDir) throws Exception {
        CompactResult found = GtfsTestFixtures.liveResult(GtfsTestFixtures.load(tempDir, "alpha"), KEY.startId(), 1);
        InFlightSearches searches = new InFlightSearches(WAIT_CHECK, result -> true);
        for (int round = 0; round < ROUNDS; round++) {
            CountDownLatch running = new CountDownLatch(1);
            CountDownLatch waiting = new CountDownLatch(1);
            Thread.ofPlatform().daemon().start(new FutureTask<>(() -> searches.joinOrRun(KEY, () -> {
                running.countDown();
                awaitLatch(waiting);
                throw new IllegalStateException("search failed");
            }, () -> {})));
            awaitLatch(running);
            waiting.countDown();

            CompactResult result;
            try {
                result = searches.joinOrRun(KEY, () -> found, () -> {});
            } catch (IllegalStateException e) {
                result = searches.joinOrRun(KEY, () -> found, () -> {});
            }

            assertThat(result).isSameAs(found);
        }
    }

    private static void awaitLatch(CountDownLatch latch) {
        try {
            assertThat(latch.await(20, TimeUnit.SECONDS)).isTrue();
        } catch (InterruptedException e) {
            throw new IllegalStateException(e);
        }
    }
}
